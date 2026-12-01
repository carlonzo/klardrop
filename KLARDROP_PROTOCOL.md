# Klardrop Protocol Documentation

This document explains the complete flow of the Klardrop protocol, including connection establishment, message transfer, acknowledgments, and status tracking.

## Table of Contents
- [Protocol Overview](#protocol-overview)
- [Connection Establishment](#connection-establishment)
- [Message Transfer Flow](#message-transfer-flow)
- [ACK (Acknowledgment) System](#ack-acknowledgment-system)
- [Status Tracking](#status-tracking)
- [Key Classes and Methods](#key-classes-and-methods)

## Protocol Overview

Klardrop uses a TCP socket-based protocol with length-prefixed messages and automatic acknowledgments for reliable message delivery.

### Message Format
```
[4-byte length (big-endian)][1-byte message type][protobuf payload]
```

### Message Types
| Type | ID | Description | Has Payload | ACK Flow |
|------|----|-------------|-------------|----------|
| `HANDSHAKE` | 0 | Device identification during connection setup | No | None |
| `TEXT` | 1 | Text message sharing | No | ACK_RECEIVED |
| `FILE` | 2 | File metadata and transfer | Yes | ACK_READY + ACK_RECEIVED |
| `ACK_READY` | 3 | Acknowledgment: ready to receive payload | No | None |
| `ACK_RECEIVED` | 4 | Acknowledgment: message/payload received | No | None |

## Transports

Klardrop is **transport-agnostic**: the same Klardrop wire format
(`[4-byte length][1-byte type][protobuf payload]`) flows over any of the
available media. Discovery and transfer can use any combination, and `Client`
picks the best transport per connection.

| Transport | Discovery | Used for transfer when… | Speed |
|---|---|---|---|
| **Klardrop TCP** (mDNS `_klardrop._tcp.`) | jmDNS / NSD | Both peers on the same Wi-Fi LAN | Fast |
| **Nearby Share TCP** (mDNS `_FC9F5ED42C8A._tcp.`) | jmDNS / NSD | Cross-app interop (e.g., Google Quick Share) | Fast |
| **Bluetooth Low Energy (BLE)** | Service-UUID scan | Wi-Fi unreachable; falls back to BLE GATT | Slow (L2CAP: 8 KB chunks; GATT fallback: ≤ ~244-byte chunks) |
| **Klardrop TCP over Tailscale** | Unicast probe of tailnet peers (`TailnetDiscovery`) | Peers on the same tailnet but not the same LAN | Fast |
| **Klardrop TCP, manually added** | Short code, IP or QR, then unicast probe | Same LAN but mDNS blocked (e.g. campus Wi-Fi) | Fast |
| **Klardrop TCP, learnt over BLE** | LAN IPv4s in the BLE handshake, then unicast probe (`LanOverBleDiscovery`) | Same LAN but mDNS blocked, peers in Bluetooth range | Fast |

### Tailscale

The tailnet carries no multicast, so mDNS never sees peers there. Instead:

- **Port.** The server binds `47470` (`DEFAULT_LISTEN_PORT`) first. If another process holds it, the
  server uses this device's remembered fallback port, or a fresh one that becomes the fallback.
  The bound port is sent as `listenPort` in every handshake.
- **Known endpoints.** Every handshake also carries the sender's tailnet IPv4s (`tailnetAddresses`).
  After an authenticated (UKEY2) connection, both sides store the peer's port and tailnet
  addresses (`KnownEndpointsRepository`, kept for 30 days).
- **Probing.** While this device has a 100.64.0.0/10 address of its own, `TailnetDiscovery` runs a
  sweep at start, on every return to the foreground, and every minute (every 5 minutes in
  background mode). Desktop and Linux add the online peers of the same Tailscale user from
  `tailscale status --json`. Mobile and the sandboxed macOS app can't list tailnet peers, so they
  probe remembered addresses only. A probe is a cleartext greeting exchange that is closed before
  UKEY2. A peer that answers is added to the visible devices, and the eager reachability
  connector makes the real encrypted connection.

### Manual add (LAN without mDNS)

Some LANs block multicast (e.g. campus Wi-Fi), so mDNS never sees peers. The user adds the peer
by hand:

- **Flow.** One device shows its code, QR and `IP:port`; the other types the code (or an IP) or
  scans the QR. The shown address is the device's LAN IPv4: the RFC1918 one (Wi-Fi, then hotspot,
  then Ethernet) if any, else the first non-dropped Wi-Fi/Ethernet IPv4 (so public-IP Wi-Fi works).
  VPN, cellular, loopback, link-local and CGNAT addresses are never used. The QR lists that address
  first, then the other such addresses (max 4, distinct), with the live listen port.
- **Code.** The host part of the LAN IPv4, at octet granularity from the prefix length:
  `ceil((32 - prefix) / 8)` trailing octets, clamped to 1..3 (`/24` -> `37`, `/16` -> `12.37`,
  `/8` -> `20.12.37`; unknown prefix -> 2 octets). An optional `:port` may follow; the default is
  `47470`. A full `IPv4[:port]` is also accepted. The typing side prepends the leading octets of
  each of its own LAN addresses (up to 4) to the code, giving one candidate per address.
- **QR payload (v1).** `klardrop://add?v=1&id=<8-char shortDeviceId>&ip=<ipv4>[,<ipv4>...]&port=<port>`.
  The scheme and `add?` are case-insensitive. `v` must be `1` and `port` 1..65535; `ip` is
  comma-separated, invalid entries are skipped, the rest deduplicated and capped at 4, and the
  payload is rejected if none is valid. Unknown params are ignored; `id` is optional. If `id` is
  present, answers from other devices are skipped; if no candidate matches, the result is
  `WrongDevice`.
- **Probe.** Every candidate is probed on the given port and on `47470`, all in parallel; the first
  usable answer in candidate order wins (answers from this device or a non-matching `id` are
  skipped) and the rest are cancelled. The probe is the same cleartext greeting exchange as for
  Tailscale, closed before UKEY2. The code or QR is only an address hint, never a trust grant:
  pairing and trust still go through UKEY2 and the normal trust flow.
- **Re-probe and expiry.** The answering address is stored in the known endpoint of the device id
  the probe returned (newest first, max 4). The `TailnetDiscovery` sweep (same schedule as above)
  re-probes saved LAN addresses without the tailnet gate or any trust check, on the remembered port
  and `47470`, but only addresses sharing their first two octets with one of this device's LAN
  addresses, and not for peers already reachable. Saved LAN addresses expire after 14 days (the
  endpoint after 30) unless a new manual add or a sweep answer from the same device id refreshes
  them.
- **Privacy.** LAN addresses are stored only by the manual-add path and, for paired peers, by LAN
  discovery over BLE (below); a TCP handshake stores only tailnet addresses and never refreshes saved
  LAN addresses, so Klardrop does not unicast-probe every café peer forever. A stored LAN address is
  removed from any other endpoint (DHCP reuse).

### LAN discovery over Bluetooth

When the LAN blocks mDNS, BLE is the only automatic way to find a peer, but the transfer should
still go over the (much faster) LAN when both devices are on it:

- **Hints.** Both BLE handshake messages (central's greeting and peripheral's reply) carry the
  sender's `listenPort` and its LAN IPv4s in `lanAddresses` (field 12; the same addresses manual
  add shows, max 4, no loopback/link-local/CGNAT/IPv6). TCP handshakes leave it empty. Older
  builds ignore the field and send none.
- **Probe.** Once the BLE session is authenticated (after UKEY2), `LanOverBleDiscovery` probes the
  peer's hints, on the hinted port and on `47470`, in parallel; the first answer in the peer's order
  that identifies as the same device id wins. Only hints sharing their first two octets with one of
  this device's LAN addresses are probed, so a peer can't steer us at arbitrary hosts.
- **Result.** The answering endpoint is added to the peer's visible-device entry as a Klardrop TCP
  connection; the Messenger then upgrades the BLE link to TCP for the next transfer. For paired
  peers the address is also saved like a manual add (so the `TailnetDiscovery` sweep re-probes it
  after the BLE link is gone); unpaired peers are never persisted.

### Bluetooth as a fallback medium

BLE is treated as **one more transport in the discovery list**, not a
replacement. It only gets used for transfers when no Wi-Fi-based path is
available, because BLE GATT is significantly slower than TCP over Wi-Fi.

How it works:

- **Discovery**: every Klardrop instance simultaneously *advertises* a
  well-known service UUID (`a5b7c3e1-7f5a-4b62-9a3c-1d8e2f4b6c8a`) and *scans*
  for other devices broadcasting the same UUID. The advertisement carries the
  device's `shortDeviceId` (8 hex chars, the same id used in mDNS service
  names) in **scan-response service-data** so peers can match it without
  opening a connection. The friendly name / OS / device-type are intentionally
  *not* in the advertisement (it's public airwaves) — they're delivered later
  via the encrypted Klardrop handshake.
- **Eager handshake**: as soon as a BLE peer is discovered, the side picked by
  `BleRoleSelector` (the device with the lexicographically smaller short id)
  opens a quick GATT session, exchanges a `HandshakeMessage` carrying
  `(deviceId, deviceName, osType, deviceType)`, and the peer's `VisibleDevices`
  entry gets enriched. The session stays in the connection pool so subsequent
  user-initiated transfers reuse it.
- **GATT service**: a single primary service exposes two characteristics — TX
  (write-with-response, central → server) and RX (notifications,
  server → client). Both carry the same length-prefixed Klardrop wire format,
  reassembled across MTU-sized chunks (`BleFraming` / `BleReassembler`).
- **L2CAP data channel (optional)**: the GATT service may carry a third,
  read-only **PSM characteristic** (`a5b7c3e4-7f5a-4b62-9a3c-1d8e2f4b6c8a`).
  Its value is the PSM of an *insecure* L2CAP CoC the peripheral listens on:
  an unsigned 16-bit **little-endian** integer, exactly 2 bytes (any other size,
  or 0, is invalid). Apple peripherals (iOS, native macOS, the macOS helper) always expose the characteristic and answer reads with ATT Read Not Permitted until the channel is published (and again after Bluetooth powers off). Android peripherals add the characteristic only when `listenUsingInsecureL2capChannel` succeeded at GATT-server start (API 29+); otherwise it is absent.
  - **Negotiation**: after GATT service discovery the central reads the PSM and
    opens the channel (no bonding; confidentiality comes from the UKEY2-encrypted transport on top, exactly as on GATT). Reading the PSM and opening the channel share one 5 s budget
    (`L2CAP_OPEN_TIMEOUT_MS`). If the characteristic is missing, the read fails,
    the PSM is invalid, the open fails, or the budget runs out, the central
    falls back to subscribing to the GATT RX characteristic exactly as before,
    so peers without L2CAP are unaffected.
  - **Framing**: when the channel opens, the whole Klardrop session runs over it (the `HandshakeMessage`, the UKEY2 handshake and every later encrypted frame) with the same byte-stream semantics as GATT
    chunks (`[4-byte length][1-byte type][protobuf payload]`, reassembled by
    the receiver). Chunks are at most 8192 bytes (`L2CAP_CHUNK_SIZE`).
  - **Platforms**: Android needs API 29+ (`listenUsingInsecureL2capChannel` /
    `createInsecureL2capChannel`); older versions stay on GATT. iOS and native
    macOS use CoreBluetooth L2CAP channels. The macOS desktop JVM build gets it
    through the helper, which reports `transport` (`"l2cap"`; absent = GATT) and
    `mtu` in the `connect` response (central) or `session_opened` event
    (peripheral). An older helper binary never sends `transport`, so it stays on
    GATT; L2CAP on macOS JVM needs the rebuilt helper.
    The Linux desktop (BlueZ) has no L2CAP path: it never publishes a PSM, and as a central it always uses GATT.
  - **Throughput log**: each session logs (tag `BleThroughput`) one line per
    transfer burst per direction, e.g.
    `BLE l2cap tx <deviceId>: <bytes> B in <ms> ms = <B/s> B/s` (`rx` for
    receive; `gatt` instead of `l2cap` on the fallback). A burst is a run of
    chunks less than 1 s apart; it is logged when the next chunk arrives ≥ 1 s after the previous one or when the session's pump ends, only if it moved at least 64 KiB; the duration runs from the first to the last chunk of the burst.
    On Android, iOS and native macOS the connect path also logs `BLE session to <peer> via L2CAP psm=<n>` or `BLE session to <peer> via GATT (<reason>)` (tag `BleL2cap`). The macOS helper instead emits `L2CAP to <peer> failed (<reason>), using GATT` and `L2CAP session <id> role=<central|peripheral> psm=<n>` as `log` events.
- **Platform implementations**: Android uses `BluetoothLeAdvertiser` /
  `BluetoothGattServer`. iOS / macOS use CoreBluetooth (`CBPeripheralManager` /
  `CBCentralManager`). The macOS desktop JVM build delegates to a small Swift
  helper subprocess (`klardrop-ble-helper`) because the JVM has no direct
  CoreBluetooth bindings; the helper speaks newline-delimited JSON over
  stdin/stdout.
- **Permissions**: Android requires the BLUETOOTH_SCAN, BLUETOOTH_ADVERTISE,
  and BLUETOOTH_CONNECT runtime permissions on API 31+. macOS bundles request
  Bluetooth via `NSBluetoothAlwaysUsageDescription` in Info.plist. iOS already
  has the same plist key.

The wire-format decision (which AD record types carry the service UUID vs the
short device id) is centralised in `BleAdvertisePayload.kt` and unit-tested in
`BleAdvertisePayloadTest` so this can't silently regress.

## Connection Establishment

### Sequence Diagram
```mermaid
sequenceDiagram
    participant Client as Client<br/>(ClientImpl)
    participant CPool as ConnectionsPool
    participant Server as Server
    participant SPool as Server ConnectionsPool
    
    Note over Client,SPool: 1. Connection Initiation
    Client->>Server: TCP Socket Connect (address:port)
    Client->>Server: HandshakeMessage(clientDeviceId)
    
    Note over Client,SPool: 2. Server Processing
    Server->>Server: handleKlardropConnection()
    Server->>Server: isAcceptedSender() validation
    Server->>Client: HandshakeMessage(serverDeviceId)
    
    Note over Client,SPool: 3. Connection Storage
    Server->>SPool: updateConnection(clientDeviceId, connectionMessenger)
    Client->>CPool: updateConnection(serverDeviceId, connectionMessenger)
    
    Note over Client,SPool: 4. Message Listening Starts
    Server->>Server: launch { connectionMessenger.acceptIncomingMessages() }
    Client->>Client: launch { connectionMessenger.acceptIncomingMessages() }
```

### Detailed Flow

#### 1. Client Initiates Connection
**Method:** `ClientImpl.connectTo(deviceId: String)`
- Location: `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/Client.kt:37`
- Checks if connection already exists via `connectionsPool.isAvailable(deviceId)`
- Gets device info from `VisibleDevices`
- Calls `establishConnection()` for each available address/port

#### 2. TCP Socket Establishment
**Method:** `ClientImpl.establishConnection(address, port, deviceId, connectionJob)`
- Location: `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/Client.kt:82`
- Creates TCP socket: `aSocket(selectorManager).tcp().connect(address, port)`
- Opens read/write channels
- Sends handshake: `writeChannel.sendMessage(handshakeMessage, serializer)`

#### 3. Server Accepts Connection
**Method:** `Server.handleKlardropConnection()`
- Location: `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/Server.kt`
- Validates sender with `isAcceptedSender()`
- Creates `ConnectionMessenger` instance
- Stores connection: `connectionsPool.updateConnection(deviceId, connectionMessenger)`
- Sends handshake response
- Starts listening: `serverScope.launch { connectionMessenger.acceptIncomingMessages() }`

#### 4. Client Completes Connection
**Method:** `ClientImpl.establishConnection()` (continued)
- Receives server handshake response
- Validates server device ID
- Creates client-side `ConnectionMessenger`
- Stores connection: `connectionsPool.updateConnection(deviceId, connectionMessenger)`
- Starts listening: `clientScope.launch { connectionMessenger.acceptIncomingMessages() }`

## Message Transfer Flow

### Text Message Transfer (No Payload)

```mermaid
sequenceDiagram
    participant Messenger as MessengerImpl
    participant CM as ConnectionMessenger
    participant MR as MessagesRouter
    participant Server as Server Side
    
    Note over Messenger,Server: 1. Send Initiation
    Messenger->>CM: send(textRequest, progressFlow)
    CM->>CM: waitForAck(messageId, ACK_RECEIVED)
    CM->>MR: onSendingMessage()
    MR->>Server: writeChannel.sendMessage(textMessage)
    
    Note over Messenger,Server: 2. Server Processing
    Server->>Server: MessagesRouter.onMessageIncoming()
    Server->>Server: TextMessageHandler.handleIncoming()
    Server->>CM: writeChannel.sendMessage(ACK_RECEIVED)
    
    Note over Messenger,Server: 3. ACK Reception
    CM->>CM: handleAckMessage(ACK_RECEIVED)
    CM->>CM: Signal waiting send() method
    CM->>Messenger: emit(MessengerSendProgress.Completed)
```

### File Message Transfer (With Payload)

```mermaid
sequenceDiagram
    participant Messenger as MessengerImpl
    participant CM as ConnectionMessenger
    participant FMH as FileMessageHandler
    participant Server as Server Side
    
    Note over Messenger,Server: 1. Send File Metadata
    Messenger->>CM: send(fileRequest, progressFlow)
    CM->>FMH: handleOutgoing(fileRequest)
    FMH->>Server: writeChannel.sendMessage(fileMessage)
    
    Note over Messenger,Server: 2. Server Ready Signal
    Server->>Server: MessagesRouter.onMessageIncoming()
    Server->>CM: writeChannel.sendMessage(ACK_READY)
    CM->>CM: handleAckMessage(ACK_READY)
    
    Note over Messenger,Server: 3. File Payload Transfer
    FMH->>Server: Stream file chunks (32KB each)
    Server->>Server: FileMessageHandler.handleIncoming()
    Server->>Server: Save file chunks
    
    Note over Messenger,Server: 4. Transfer Complete
    Server->>CM: writeChannel.sendMessage(ACK_RECEIVED)
    CM->>CM: handleAckMessage(ACK_RECEIVED)
    CM->>Messenger: emit(MessengerSendProgress.Completed)
```

## ACK (Acknowledgment) System

### Purpose
The ACK system ensures reliable message delivery by:
- Confirming message reception
- Detecting connection drops
- Enabling automatic retry with connection recovery

### ACK Types

#### ACK_READY (Type 3)
- **When:** Sent by server before processing payload messages (FILE)
- **Purpose:** Indicates server is ready to receive file data
- **Flow:** Client waits for ACK_READY before sending file payload

#### ACK_RECEIVED (Type 4)
- **When:** Sent by server after successfully processing any message
- **Purpose:** Confirms message was received and processed
- **Flow:** Client waits for ACK_RECEIVED to complete transfer

### ACK Implementation Details

#### Server-Side ACK Generation
**Location:** `MessagesRouterImpl.onMessageIncoming()`
- Path: `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/router/MessagesRouter.kt:43`

```kotlin
// For payload messages (FILE): Send ACK_READY before processing
if (message.hasPayload && !isAckMessage) {
    val ackReady = MessageAcknowledgment(AckType.READY, message.id)
    writeChannel.sendMessage(ackReady, messageSerializer)
}

// Process message through appropriate handler
messageHandler.handleIncoming(message, readChannel, receiveFlow)

// Send ACK_RECEIVED after successful processing
if (!isAckMessage) {
    val ackReceived = MessageAcknowledgment(AckType.RECEIVED, message.id)
    writeChannel.sendMessage(ackReceived, messageSerializer)
}
```

#### Client-Side ACK Waiting
**Location:** `ConnectionMessenger.send()`
- Path: `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/ConnectionMessenger.kt:98`

```kotlin
if (message.hasPayload) {
    // Send message metadata through router
    messagesRouter.onSendingMessage(...)
    // Wait for ACK_RECEIVED (handler manages payload internally)
    waitForAck(message.id, AckType.RECEIVED)
} else {
    // Send message through router
    messagesRouter.onSendingMessage(...)
    // Wait for ACK_RECEIVED
    waitForAck(message.id, AckType.RECEIVED)
}
```

#### ACK Correlation System
**Location:** `ConnectionMessenger`
- Uses `pendingAcks: MutableMap<Int, PendingAck>` to track expected ACKs
- `waitForAck()` creates Channel and waits with 10-second timeout
- `handleAckMessage()` matches received ACKs by message ID and signals waiting threads

### ACK Timeout and Recovery
**Location:** `MessengerImpl.handleKlardropTransfer()`
- Path: `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/Messenger.kt:103`

```kotlin
// Retry logic with exponential backoff
while (attempt <= maxRetries) {
    try {
        connectionMessenger.send(messageRequest, flow) // May throw ACK timeout
        return true
    } catch (exception) {
        if (exception.message?.contains("ACK timeout") && attempt <= maxRetries) {
            connectionsPool.closeConnection(deviceId) // Force cleanup
            delay(exponentialBackoffDelay) // Wait before retry
        }
    }
}
```

## Status Tracking

### MessengerSendProgress States

The transfer status is tracked through `MessengerSendProgress` sealed interface:

```kotlin
sealed interface MessengerSendProgress {
    data object Pending : MessengerSendProgress
    data class InProgress(val percentage: Int) : MessengerSendProgress  
    data object Completed : MessengerSendProgress
    data class Error(val message: String) : MessengerSendProgress
}
```

### Status Flow Sequence

#### 1. Transfer Initiation
**Location:** `MessengerImpl.send()`
```kotlin
flow.emit(Pending) // Initial state
```

#### 2. Connection Establishment
**Location:** `MessengerImpl.getOrEstablishConnection()`
- Uses existing connection if available and open
- Creates new connection if needed via `client.connectTo(deviceId)`

#### 3. Message Sending Progress
**Location:** `FileMessageHandler.handleOutgoing()` (for files)
```kotlin
// During file upload
flow.emit(InProgress(percentage)) // Progress updates every 32KB chunk
```

#### 4. ACK Waiting
**Location:** `ConnectionMessenger.send()`
- Waits for appropriate ACKs (ACK_READY for files, ACK_RECEIVED for all)
- On timeout: throws exception → triggers retry logic

#### 5. Transfer Completion
**Location:** `ConnectionMessenger.send()`
```kotlin
flow.emit(MessengerSendProgress.Completed) // Success
// OR
flow.emit(MessengerSendProgress.Error("...")) // Failure
```

### Receive Status Tracking

Message reception is tracked through `ReceiveMessageUpdate`:

```kotlin
data class ReceiveMessageUpdate(
    val messages: List<Message> = emptyList(),
    val status: ReceiveMessageStatus,
    val progress: Float = 0f
)

sealed interface ReceiveMessageStatus {
    data object Pending : ReceiveMessageStatus
    data class InProgress(val percentage: Int) : ReceiveMessageStatus
    data object Completed : ReceiveMessageStatus
    data object Error : ReceiveMessageStatus
}
```

## Key Classes and Methods

### Core Communication Classes

#### MessengerImpl
- **Purpose:** High-level message sending interface
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/Messenger.kt:29`
- **Key Methods:**
  - `send(deviceId, messageRequest): Flow<MessengerSendProgress>`
  - `handleKlardropTransfer()` - Retry logic with connection recovery
  - `getOrEstablishConnection()` - Connection management

#### ConnectionMessenger
- **Purpose:** Manages individual socket connections and ACK correlation
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/ConnectionMessenger.kt:19`
- **Key Methods:**
  - `send(sendRequest, flow)` - Send message and wait for ACKs
  - `acceptIncomingMessages()` - Message listening loop
  - `handleAckMessage(ack)` - ACK correlation and signaling
  - `waitForAck(messageId, ackType)` - ACK waiting with timeout

#### MessagesRouterImpl
- **Purpose:** Routes messages to appropriate handlers and generates ACKs
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/router/MessagesRouter.kt:37`
- **Key Methods:**
  - `onMessageIncoming()` - Process incoming messages and send ACKs
  - `onSendingMessage()` - Route outgoing messages to handlers

#### Server
- **Purpose:** Accept connections and detect protocol type
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/Server.kt`
- **Key Methods:**
  - `startServer()` - Start listening for connections
  - `handleKlardropConnection()` - Process Klardrop protocol connections

#### ClientImpl
- **Purpose:** Establish outgoing connections
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/Client.kt:22`
- **Key Methods:**
  - `connectTo(deviceId)` - Initiate connection to remote device
  - `establishConnection()` - TCP socket setup and handshake

### Message Handling Classes

#### TextMessageHandler
- **Purpose:** Handle text message sending/receiving
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/message/TextMessageHandler.kt`

#### FileMessageHandler  
- **Purpose:** Handle file transfer with chunked streaming
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/message/FileMessage.kt:46`
- **Key Methods:**
  - `handleOutgoing()` - Send file metadata and stream payload
  - `handleIncoming()` - Receive file metadata and payload chunks

#### AckMessageHandler
- **Purpose:** Handle ACK message processing (minimal implementation)
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/message/AckMessage.kt:10`

### Support Classes

#### ConnectionsPool
- **Purpose:** Manage active connections per device
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/ConnectionsPool.kt`

#### MessageSerializer
- **Purpose:** Serialize/deserialize Protocol Buffer messages
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/communication/MessageSerializer.kt`

#### VisibleDevices
- **Purpose:** Track discovered devices and their connection info
- **Location:** `common/src/commonMain/kotlin/com/carlom/klardrop/common/discovery/VisibleDevices.kt`

## Message Listening Loops

### Server-Side Listening
**Where:** `Server.handleKlardropConnection()`
```kotlin
serverScope.launch {
    connectionMessenger.acceptIncomingMessages() // Continuous loop
}
```

### Client-Side Listening  
**Where:** `ClientImpl.establishConnection()`
```kotlin
clientScope.launch {
    connectionMessenger.acceptIncomingMessages() // Continuous loop  
}
```

### Message Processing Loop
**Where:** `ConnectionMessenger.acceptIncomingMessages()`
```kotlin
while (!readChannel.isClosedForRead) {
    messagesRouter.onMessageIncoming(deviceId, writeChannel, readChannel) { ack ->
        handleAckMessage(ack) // ACK correlation
    }
}
```

This continuous loop:
1. Reads incoming messages from the socket
2. Routes non-ACK messages to appropriate handlers
3. Handles ACK messages through correlation system
4. Automatically generates ACK responses (server-side)
5. Continues until connection is closed

The beauty of this design is that both client and server run identical message listening loops, with the only difference being that servers automatically generate ACKs while clients correlate received ACKs with pending sends.