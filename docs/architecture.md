# Architecture

javapower is a JVM-based Power ISA emulator. Its first targets are stock FreeBSD 15.1 ppc64le,
FreeBSD 15.1 powerpc64 (big-endian) and openSUSE Tumbleweed ppc64le, booted to an interactive
console.

## Machine model

- PAPR `pseries` guest, mirroring QEMU's `-M pseries,ic-mode=xics -cpu power9` closely enough to
  run the stock SLOF firmware unmodified. We build SLOF ourselves from the same tag and toolchain as
  QEMU's `/usr/share/qemu/slof.bin` and ship it in the `firmware-slof` module; the only change is
  the product name in its boot banner (`Javapower Starting`).
- The emulator is the hypervisor: the guest runs with MSR[HV]=0 and `sc 1` in supervisor state is a
  direct call into `Hypervisor.hcall` (QEMU's "virtual hypervisor" arrangement).
- POWER9 DD2.2 (PVR 0x004e1202), ISA 3.0B, big- and little-endian: SLOF is BE; the FreeBSD
  powerpc64 kernel and userland are BE (ELFv2) and run 32-bit BE powerpc binaries (COMPAT_FREEBSD32,
  MSR[SF]=0) with LPCR[ILE]=0; the other kernels are LE.
- Radix MMU only: the guests negotiate radix through CAS. Hash/SLB is out of scope for now.
- XICS interrupts via hcalls. VIO devices (nvram, vty, v-scsi, then the devices added through
  `MachineConfig`: an l-lan virtual Ethernet device for each network, and embedders' own), and
  on the PCI host bridge the PCI devices an embedder adds, virtio ones through a virtio PCI
  transport (see [PCI devices](#pci-devices)).
- Memory-mapped I/O: real addresses outside RAM reach the regions of an `MmioBus`, which
  embedders fill through `MachineConfig.addMmio` (see [Memory-mapped I/O](#memory-mapped-io)).
- Devices with host-side backends: the console (`CharBackend`), SCSI disks (`BlockBackend`) and
  network devices (`NetBackend`). Guest output to a backend is a synchronous call on the CPU
  thread that produced it; input arrives on the backend's own threads and goes straight to the
  device (the console's buffer, or a network frame DMAed into a receive buffer the guest
  posted) under the device's lock, which no backend call is made under. Network frames are
  kept out of saved states: a save or load stops deliveries until a CPU runs again, so device
  state and RAM agree.

## VIO devices

Every VIO device is a `VioDevice` subclass in one ordered list: nvram, vty and v-scsi at unit
addresses 0x71000000 to 0x71000002, then the devices the configuration adds, at the following
addresses in the order they were added (`MachineConfig.addedVio`, which every kind of added VIO
device goes through). The machine assigns each one its interrupt source and TCE table, routes
the CRQ, TCE and H_VIO_SIGNAL hypercalls to it by unit address, generates its device tree node,
resets, quiesces, saves and loads it, and describes the added ones in the hardware check.
Embedders' own devices are added the same way (`MachineConfig.addVioDevice`); the members of
`VioDevice` they may use and override, and the threads that call them, are documented on the
class.

Consoles after the first (`MachineConfig.addConsole`) are `Vty` devices in that same list, so
they take unit addresses in the order consoles and other devices were added, and their
interrupts, saved input and hardware description come from the generic code. A named console's
node has a `label` property, which is also its `hardwareIdentity`. H_PUT_TERM_CHAR and
H_GET_TERM_CHAR find the vty by unit address; address 0 means the first console, which also has
the lowest address, as QEMU picks the vty with the lowest one. `/chosen/stdout-path` names the
first console. A machine has at most eight vtys, the number of `hvc` devices Linux has, and each
needs a `CharBackend` of its own; a vty starts its backend in `startDevice` and closes it in
`closeDevice` only if it was started, as the machine does for the first console.

## WebSocket consoles

`WsConsoleServer` (module `ws-console`) serves consoles over HTTP/1.1 and RFC 6455, with the JDK
alone; [websocket-console.md](websocket-console.md) describes the protocol, limits and security
rules, which are rhyp's, so that one client and one page serve both emulators.

- Threads: an accept thread waits on a selector for the non-blocking listening socket (so an
  interrupt cannot close it, and an error taking one connection ends only that connection); each
  connection has a thread that reads the request and then the client's frames, and a WebSocket
  also a writer thread. The socket is non-blocking and registered with two selectors, one per
  direction, so that each side waits with its own timeout (request head, stall, closing
  handshake) and `shutDown` from any thread ends both. All are daemon threads named
  `javapower-ws-...`; `close` joins them.
- The reader (`FrameReader`) checks each frame header against RFC 6455 and the message limit
  before it reads the payload, which it copies out of a fixed 16 KiB buffer or reads straight
  into the message, grown by doubling up to `maxMessage`: memory and work are bounded by the
  limits and linear in the data, however the client declares or splits it.
- A `WsConsole` is a `CharBackend`. `write` (on a CPU thread) appends to the scrollback and to
  each client's bounded queue under the console's output lock and returns; it never touches a
  socket. Input is delivered to the machine's sink on the connection threads, as any backend's
  input arrives on its own threads; `close` waits for deliveries in progress on other threads,
  so the sink is never called after it returns, except by calls that are themselves inside a
  `close` of some console or the server: a close made from a sink parks every sink call its
  thread is making, on every console, so sinks may close any consoles (a whole machine) and the
  server without waiting for each other. `WsConsoleServer.close` from outside a connection
  thread returns only when all the server's threads have ended, including one an earlier close
  from its own sink could not wait for.
- The reader (`FrameReader`) hands a message to the sink in the array it was assembled in and
  checks text for UTF-8 in place, so a message costs about twice its size in allocation and at
  most 1.5 times `maxMessage` held at once.
- `TeeCharBackend` (in `platform`) puts one console on several backends; the CLI uses it for the
  first console (standard input and output plus the server) and for `--console tcp:` consoles
  when `--ws` is given.

## SCSI devices and removable media

The v-scsi adapter (`VScsi`) carries SRP over the CRQ and hands each command to a `ScsiTarget`;
the targets are `ScsiDisk`s of three types: a fixed disk, an MMC CD-ROM, and a disk with a
removable medium (QEMU's `scsi-hd`, `scsi-cd` and `scsi-hd,removable=on`). A command completes
inside the H_SEND_CRQ that carries it, under the adapter's device lock.

- The medium of a CD-ROM or removable disk drive is a `BlockBackend` the embedder changes with
  `ScsiDisk.changeMedium` from any thread; the drive may be empty. Each `ScsiDisk` has a lock of
  its own, taken after the adapter's device lock and held for a whole command, the backend calls
  included, and by `changeMedium`. So a change waits for the command in progress and afterwards
  no command touches the old backend: its owner may unmap it at once.
- The guest learns of a change from sense data, as on hardware: NOT READY, MEDIUM NOT PRESENT
  (3Ah) from an empty drive; one UNIT ATTENTION 28h/00h after a medium went in (QEMU reports a
  unit attention with 3Ah first, we do not); for a CD-ROM also a NewMedia or MediaRemoval event
  in GET EVENT STATUS NOTIFICATION. A target holds one unit attention: a pending reset one stays
  and stands for the medium change too.
- The guest's eject (START STOP UNIT) only cuts the guest off from the medium; the embedder,
  told through `ScsiDisk.onGuestEject`, takes it out. The guest's removal lock (PREVENT ALLOW
  MEDIUM REMOVAL) stops the guest's own eject, not `changeMedium`.
- Saved state: the drive is hardware, the medium is not. The hardware description lists each
  device's medium size (-1: none) and write protection as it always did; for drives with
  removable media these are not compared, and a difference from the medium in the drive at the
  load is reported to the guest as a medium change. The per-target state in the `"PAPR"` record
  keeps the layout of the first release. State that has no place there goes into optional
  tagged sections at the end of that record, written only when there is something in them:
  `"MEDI"` holds media events a CD-ROM has still to report.

## Modules

| Module | Package | Contents |
|---|---|---|
| `core` | `org.boxtheta.javapower.core` | Shared contracts: `CpuState`, `Op`, `DecodeTable`, `GuestMemory`, `PhysicalMemory`, `MmioBus` (with `MmioRegion` and `MmioHandler`), `Hypervisor`, `PpcException`, `Msr`, `Spr`. Every other module builds on these, so change them with care. |
| `cpu-int` | `org.boxtheta.javapower.cpu` | Integer/branch/system instructions, run loop, JIT, interrupt delivery, timebase/decrementer, radix MMU. |
| `cpu-fpvec` | `org.boxtheta.javapower.fpvec` | Software float, FP, VMX (Altivec), VSX, DFP instructions. |
| `platform` | `org.boxtheta.javapower.papr` | Machine, device tree, hcalls, RTAS, XICS, VIO devices, PCI devices and the virtio PCI transport, disk and console backends. |
| `emulator` | `org.boxtheta.javapower` | The embedding entry point: one artifact that pulls in the CPU and platform modules. |
| `app` | `org.boxtheta.javapower.app` | CLI and integration wiring. |
| `firmware-slof` | `org.boxtheta.javapower.firmware.slof` | The SLOF image (gzip resource, built by `firmware-build/`) and `SlofFirmware`. |
| `ws-console` | `org.boxtheta.javapower.wsconsole` | The WebSocket console server (`WsConsoleServer`, `WsConsole`); see [WebSocket consoles](#websocket-consoles). |

`cpu-int`, `cpu-fpvec` and `platform` depend only on `core`, never on each other; `emulator`
combines them and `app` depends on everything. `firmware-slof` has no dependencies at all (the JDK
decompresses the image), and no library module depends on it: only `app` and tests do. Embedders
pass `SlofFirmware.image()` to `MachineConfig.firmware`; there is no default firmware.

`ws-console` is the one other exception: it depends on `platform`, for the `CharBackend`
interface its consoles implement and nothing else, and only `app` depends on it. It is a module
of its own, not part of `platform` or `emulator`, so that an embedder who wants no network
listener does not get an HTTP and WebSocket server (code and attack surface) in its dependencies;
rhyp keeps the same server behind an off-by-default feature for that reason. Moving `CharBackend`
to `core` instead would have broken the library API. The server knows nothing of the pseries
machine, so any machine whose devices take a `CharBackend` can use it.

## Memory-mapped I/O

An `MmioBus` (in `core`, since the MMU in `cpu-int` consults it) holds the MMIO regions of one
machine: real address ranges, each with an `MmioHandler` and the byte order of its values. The
`Machine` owns the bus and maps the embedder's regions on it; the `emulator` module hands it to
the `CpuDomain`, whose CPUs' MMUs consult it. Platform code can map and unmap regions while the
CPUs run, which PCI BARs need.

- RAM stays as fast as without MMIO. The MMU looks at the bus only where it used to raise the
  machine check for unassigned memory: real mode's bounds check, and a table walk that ends
  outside RAM. MMIO pages never enter the software TLB, so the TLB hit path, the JIT's inline
  RAM accesses (`JitRt`, `RamAccess`), the code `RegionCompiler` generates and the vector
  handlers' fast path (`GuestMemory.ramAddress`, which answers only for RAM) are unchanged:
  compiled code reaches MMIO through its existing slow path, the MMU's full access methods. Each
  MMIO access walks the page table again, which is cheap next to a device access and means a
  region unmapped or moved is never reached through a stale translation.
- The MMU signals an MMIO access with a preallocated exception (one per MMU, no stack trace)
  from its translation method, caught by the access method, which calls the handler. The bus
  publishes an immutable sorted array of regions through a volatile field, so lookups take no
  lock and a change is seen by every lookup after it.
- Accesses: a naturally aligned access of 1, 2, 4 or 8 bytes wholly inside one region calls the
  handler, with the value converted between the region's byte order and MSR[LE]'s (the
  hypercalls are big-endian). Everything else outside RAM keeps today's machine check (QEMU's
  POWER9 codes for unassigned memory): unaligned accesses (QEMU's default for device regions),
  accesses that leave a region or cross a page into one, instruction fetches (QEMU can execute
  from MMIO; no guest of ours does), and handler bus errors (`MmioHandler.BusError`, QEMU's
  `MEMTX_ERROR`). Instructions wider than 8 bytes make their usual 8-byte or smaller accesses,
  as QEMU splits them.
- Reservation and atomic instructions (`l*arx`, `st*cx.`, `lwat`, `ldat`, `stwat`, `stdat`)
  on a region take a DSI with DSISR bit 37, and `dcbz` an alignment interrupt, as the
  architecture specifies for caching-inhibited storage, before the device sees any access.
  QEMU performs them on the device instead. `dcbf`, `dcbst` and `icbi` translate the address but
  no longer load from it (QEMU loads), so a device never sees them.
- `H_LOGICAL_CI_LOAD`/`STORE` (and the `CACHE` forms) reach the same regions, under the same
  rules; a failed access loads 0 or drops the store, as QEMU does for unassigned memory.
- Handlers run on the CPU threads, concurrently, with no machine lock held, so they may drive
  XICS (a leaf lock). The embedder's regions take interrupt sources from `Xics.IRQ_MMIO`
  (0x1f00, the top 256 sources), away from the VIO, PCI LSI and MSI numbers QEMU allocates.
- Embedder regions may not overlap RAM, each other, or the PCI host bridge windows (32 TiB to
  64 TiB, QEMU's `SPAPR_PCI_BASE` to `SPAPR_PCI_LIMIT`), and lie below 2^57, the end of what a
  radix PTE addresses. Their device tree nodes are children of the root, after the machine's own
  nodes. The saved state's hardware record lists them (name, base, size, byte order, interrupt)
  only when there are any, and an `"MMIO"` record holds each handler's own state, so states of
  machines without regions are unchanged.

## PCI devices

PHB 0, the PCI host bridge QEMU's `pseries` always creates, holds the PCI devices an embedder
adds with `MachineConfig.addPciDevice` (`Phb` in `platform`). There is no hot-plug: the devices
are placed in their slots when the machine is built, those given a slot first, then the others
in the order they were added, each into the lowest free slot.

- Enumeration: like QEMU, the machine puts a node per device under the bridge's node (name from
  the class code, `reg`, ids, `interrupts`, `ibm,loc-code`, `ibm,my-drc-index`, in QEMU's
  property order) and keeps `qemu,phb-enumerated`, so SLOF does not scan the bus: it walks those
  nodes, assigns BARs through RTAS from the windows in the bridge's `ranges`, writes
  `assigned-addresses` and enables decoding. Linux and FreeBSD then read configuration space
  through RTAS (`ibm,read-pci-config`; the forms without a BUID fail as in QEMU) and route
  interrupts through the bridge's `interrupt-map`. The slot's PCI DR connector is populated.
  The device tree of a machine without PCI devices is unchanged.
- `PciDevice` holds the 256 bytes of conventional configuration space with QEMU's write masks:
  writable command bits (I/O, memory, bus master, SERR, INTx disable), cache line size and
  interrupt line, write-one-to-clear status error bits, BARs that keep their type bits and decode
  a naturally aligned range, read-only capabilities, plain storage elsewhere after the header.
  Accesses come from RTAS under the machine lock and the device's configuration lock.
- BARs: when the guest writes a BAR or the command register, the device recomputes each BAR's
  PCI address (QEMU's `pci_bar_address` rules) and remaps it on the machine's `MmioBus` at the
  real address the bridge's windows give it: the I/O window (ports 0 to 0xffff at 32 TiB), the
  32-bit memory window (PCI 2 to 4 GiB at 32 TiB + 2 GiB) or the 64-bit one (PCI 33 TiB to
  34 TiB at the same real addresses). A BAR outside the windows or overlapping another BAR is
  left unmapped. Remapping while CPUs run is safe because the bus never lets a translation to a
  region outlive a lookup. BAR regions are little-endian.
- Interrupts: INTx only. Pin p of slot s drives LSI `0x1200 + (s + p - 1) % 4`, QEMU's swizzle,
  which the existing `interrupt-map` describes; the bridge counts the devices asserting each LSI
  and drives the XICS source while any does. INTx disable in the command register masks a pin.
  The `ibm,change-msi` family still answers as for a device without MSI: no guest driver we
  support needs MSI (Linux's and FreeBSD's virtio drivers fall back to INTx, FreeBSD's `vtrnd`
  even polls), so MSI-X was left out.
- DMA: `PciDevice.dmaRead`/`dmaWrite` translate bus addresses through the bridge's TCE table
  (LIOBN 0x80000000, a 1 GiB window of 4 KiB pages) while bus mastering is enabled. The DDW
  calls (`ibm,query-pe-dma-window` and the rest) still fail with a parameter error, so Linux uses
  that window instead of the 64-bit direct window QEMU would create.
- The virtio PCI transport (`VirtioPciDevice`, virtio 1.1 section 4.1) builds what QEMU's
  `virtio-*-pci,vectors=0` builds on a conventional PCI bus: one 16 KiB 64-bit BAR with the common
  configuration, ISR, device configuration and notification areas (multiplier 4), described by
  vendor capabilities plus the PCI configuration access capability. By default, as in QEMU, a
  device type with a legacy interface is transitional: it also has the legacy registers in I/O BAR
  0 and the legacy device id; other types are modern only. It offers VIRTIO_F_VERSION_1,
  RING_INDIRECT_DESC and RING_EVENT_IDX, not ACCESS_PLATFORM, so addresses in the split rings are
  guest real addresses, as QEMU's virtio devices use by default and the stock pseries drivers
  expect. As in QEMU, features the driver writes that were not offered are dropped and VERSION_1
  is not insisted on; without VERSION_1 the rings are in the legacy byte order, that of the CPU
  that last reset the device (big-endian at a machine reset). Linux uses the modern interface.
  FreeBSD uses the legacy interface of a transitional device; its modern driver byte-swaps the
  registers twice on a big-endian kernel and so negotiates no features and programs swapped ring
  addresses (under QEMU as well), which the transport refuses as misaligned. The device-specific
  part is a `VirtioDevice`; `VirtioRng` is the built-in one, which works as QEMU's: only after
  DRIVER_OK, on every kick and every status write, in rounds of the smaller of the device-writable
  bytes available and 64 KiB, handed out over the requests it pops and announced to the driver
  once per round. The count is kept in 32 bits and ends the moment it reaches 0xffffffff, later
  requests neither counted nor checked. The bytes are counted while a status write is in place and
  given out once it stands, so an error in handing them out leaves DEVICE_NEEDS_RESET set. A
  request it filled while another CPU's status write kept it from its queues is completed, with
  the same bytes, once the status lets it.
- Errors and addresses outside RAM, as QEMU (whose virtio DMA goes to the machine's address
  space): an error the device cannot recover from breaks it (QEMU's `virtio_error`) until it is
  reset by the driver (status 0, or a legacy page frame number of 0) or the machine; other status
  writes do not mend it. `VirtioDevice.needsReset` is ignored while the status is 0, so a device's
  late report cannot break a freshly reset one; the errors the transport detects follow QEMU at
  any status. A broken device ignores kicks, hands out no requests, drops completions and raises
  no interrupt; with VERSION_1 in the driver's features the status gains DEVICE_NEEDS_RESET and,
  after DRIVER_OK, a configuration interrupt with both ISR bits, and without it nothing shows.
  Rings are checked when they are programmed (legacy page frame number, `queue_enable`, and
  feature writes while EVENT_IDX makes them longer): one that starts in RAM and runs past its end,
  or past 2^64, breaks the device, and so does a misaligned one (QEMU accepts those); one wholly
  outside RAM is used, reads giving 0 and writes dropped. A ring address of 0 is no ring: no
  descriptor table or available ring leaves the queue empty, no used ring means completions are
  not written and never free their place in the queue. Each request is checked when it is popped:
  loops, bad heads and next indices, a pop with as many requests in flight as the queue has
  entries, zero-length buffers, a readable buffer after a writable one, indirect tables of a bad
  length or running past the end of RAM (one wholly outside RAM reads as zero-length buffers). The
  available index running ahead by more than the queue size is an error of the entropy device's
  walk of the available requests, not of a pop, as in QEMU. Only the head may refer to an indirect
  table, with or without the feature. Buffers may lie outside RAM: those parts read 0 and take no
  writes (a buffer running past 2^64 continues at address 0), and they hold QEMU's bounce buffer,
  4096 bytes for the whole machine (`Phb.virtioBounce`), until the request is completed or
  dropped. A buffer is taken in pieces from its start: in RAM directly, outside it from what is
  left of the bounce buffer; a piece that finds none left breaks the device. After a load the
  requests to pop again take back their share at the first CPU entry or pump. MMIO is not reached
  from rings or buffers (QEMU would access the region).
- Threads and locks: each transport has one lock guarding its registers and every virtqueue;
  `Virtqueue` and `VirtqueueRequest` take it for each call and read or write guest RAM under it,
  so a device reset (which takes it) never races a copy into memory the guest reclaims, and
  requests popped before a reset are stale afterwards. Device hooks are called without it, so a
  device may take its own locks and call back into the transport. The lock order is machine lock,
  device configuration lock, a device's own lock, transport lock, INTx lock, bridge LSI lock,
  XICS. Only a reset makes a request stale: while the driver's status keeps the device from its
  queues a request waits (`VirtqueueRequest.tryComplete` says `NOT_NOW`), and
  `VirtioDevice.queuesUsable` tells the device when the status lets it complete again; a device
  records a waiting request and completes it there under a lock of its own, so that the call
  cannot slip between the refusal and the recording.
- Saved state: a `"PCI "` record after `"PAPR"`, only when there are PCI devices, holds each
  device's configuration space, interrupt level and own state (for virtio: the transport
  registers, each queue's addresses and indices, and the device's state, then optional tagged
  sections as in the `"PAPR"` record: `"BRKN"`, one byte, holds the broken flag when it differs
  from DEVICE_NEEDS_RESET in the status, which otherwise stands for it). Requests popped and not
  completed are saved as to be popped again; after a load `Machine.pump` tells the device once the
  guest runs, since RAM is loaded after the platform, and the status lets the device use the
  queue. The places requests take in a queue are not saved but derived from the indices (those
  without a used ring keep theirs, as under QEMU). Rings need not lie in RAM. The hardware
  description gains a `"PCI "` section (slot, model, ids, class, pin, BARs and the device's own
  description).

## Library API

The emulator is published as a library as well as a CLI. Maven coordinates are
`org.boxtheta.javapower:javapower-<module>`, and Java packages are
`org.boxtheta.javapower.<module package>`.

Public types are library API: embedders construct and drive the machine from their own code. So
there is no `System.exit`, no reliance on stdin/stdout outside the backends meant for it, no global
mutable state, and host resources (threads, files) must be closeable.

## Java versions

- Java 21 language level (`--release 21`, JDK 21 toolchain).
- `core` and `cpu-int` are multi-release jars: `src/main/java22` (compiled `--release 22`) holds
  the `MemorySegment` versions of `PhysicalMemory` and `cpu.RamAccess`; the Java 21 versions keep
  RAM in heap `byte[]` chunks (atomic CAS on byte-array views works on JDK 21, not on 27). Only
  classes that must differ go there, with the same public API (checked by `validateMultiRelease`).
- No runtime dependencies. The one bundled third-party library is ASM (BSD-3-Clause), relocated
  at build time into `org.boxtheta.javapower.cpu.internal.asm` inside the `cpu-int` jar; the JIT
  generates bytecode with it. ASM stays out of the published POMs.
