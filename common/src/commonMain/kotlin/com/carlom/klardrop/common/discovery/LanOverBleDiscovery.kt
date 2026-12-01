package com.carlom.klardrop.common.discovery

import com.carlom.klardrop.common.communication.message.HandshakeMessage
import com.carlom.klardrop.common.persistence.KnownEndpointsRepository
import com.carlom.klardrop.common.utils.Coroutines
import com.carlom.klardrop.common.utils.log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * LAN discovery over Bluetooth: when the LAN blocks mDNS/Bonjour, BLE is the only way two
 * Klardrop devices find each other. The BLE handshake carries the sender's LAN IPv4 addresses
 * ([HandshakeMessage.lanAddresses]) and listen port; this class probes them and, when the same
 * device answers on the LAN, adds a [DeviceConnection.KlardropConnection] to its
 * [VisibleDevices] entry. From there the existing machinery takes over: the Messenger upgrades a
 * live BLE link to TCP. For paired peers the address is also remembered (as with a manual add) so
 * [TailnetDiscovery] keeps re-probing it after the BLE link goes away; strangers met over BLE are
 * never persisted, so we don't unicast-probe them for days afterwards.
 *
 * Only addresses sharing their first two octets with one of this device's own LAN addresses are
 * probed — the same "same network" test the manual-add re-probe uses — so a peer can't make us
 * dial arbitrary hosts, and we don't burn connect timeouts on a network we aren't on. An answer
 * only counts when it identifies as the device we handshook with over BLE.
 */
internal class LanOverBleDiscovery(
  coroutines: Coroutines,
  private val visibleDevices: VisibleDevices,
  private val currentDeviceProvider: CurrentDeviceProvider,
  private val defaultPort: Int,
  private val probe: suspend (address: String, port: Int) -> HandshakeMessage?,
  /** This device's current LAN IPv4 addresses. */
  private val ownLanAddresses: suspend () -> List<String>,
  private val knownEndpoints: KnownEndpointsRepository? = null,
  /** Only paired peers get their LAN address remembered across sessions. */
  private val isTrusted: suspend (deviceId: String) -> Boolean = { false },
) {

  private val scope = coroutines.newScope(SupervisorJob() + coroutines.ioDispatcher)
  private val inFlightMutex = Mutex()
  private val inFlight = mutableSetOf<String>()

  /** Fire-and-forget: probes [peer]'s LAN hints off the BLE handshake path. */
  fun onBleHandshake(peer: HandshakeMessage): Job? {
    if (peer.lanAddresses.isEmpty()) return null
    return scope.launch {
      runCatching { probeLanHints(peer) }
        .onFailure { if (it is CancellationException) throw it else log(TAG, "LAN probe for ${peer.deviceId} failed", it) }
    }
  }

  /**
   * Probes [peer]'s advertised LAN addresses. Returns the endpoint that answered as [peer], or
   * null when none did, the hints were filtered out, or a probe for the same peer is in flight.
   */
  internal suspend fun probeLanHints(peer: HandshakeMessage): DeviceConnection.KlardropConnection? {
    val selfId = currentDeviceProvider.get().shortDeviceId
    if (peer.deviceId.isEmpty() || peer.deviceId == selfId) return null

    val ownLan = ownLanAddresses()
    val addresses = peer.lanAddresses
      .map { it.trim() }
      .filter { it.isLanHintAddress() && it !in ownLan && ownLan.any { own -> sharesTwoOctets(it, own) } }
      .distinct()
      .take(MAX_LAN_HINTS)
    if (addresses.isEmpty()) {
      log(TAG, "No LAN hint of ${peer.deviceId} is on one of our networks (${peer.lanAddresses})")
      return null
    }

    val existing = visibleDevices.getDevice(peer.deviceId)?.getKlardropConnection().orEmpty()
    existing.firstOrNull { it.address in addresses }?.let {
      log(TAG, "${peer.deviceId} already has LAN endpoint ${it.address}:${it.port}")
      return it
    }

    if (!inFlightMutex.withLock { inFlight.add(peer.deviceId) }) return null
    try {
      val ports = listOf(peer.listenPort, defaultPort).filter { it in 1..65535 }.distinct()
      if (ports.isEmpty()) return null
      val candidates = addresses.flatMap { address -> ports.map { port -> address to port } }
      log(TAG, "Probing ${candidates.size} LAN endpoint(s) of ${peer.deviceId} learnt over BLE")

      val found = coroutineScope {
        val probes = candidates.map { (address, port) -> async { probe(address, port) } }
        try {
          // Probe in parallel, decide in candidate order (the peer's preferred address first).
          for ((idx, deferred) in probes.withIndex()) {
            val answer = deferred.await() ?: continue
            if (answer.deviceId != peer.deviceId) continue
            val (address, port) = candidates[idx]
            return@coroutineScope answer to DeviceConnection.KlardropConnection(
              address,
              answer.listenPort.takeIf { it > 0 } ?: port,
            )
          }
          null
        } finally {
          probes.forEach { it.cancel() }
        }
      }

      if (found == null) {
        log(TAG, "${peer.deviceId} did not answer on its LAN addresses $addresses")
        return null
      }
      val (answer, connection) = found
      log(TAG, "Found ${peer.deviceId} on the LAN at ${connection.address}:${connection.port} via BLE hint")
      visibleDevices.onNewDeviceVisible(
        DeviceInfo(
          deviceId = answer.deviceId,
          name = answer.deviceName.ifBlank { peer.deviceName.ifBlank { answer.deviceId } },
          deviceType = answer.deviceType,
          osType = answer.osType,
        ),
        connection,
      )
      knownEndpoints?.let { endpoints ->
        runCatching {
          if (isTrusted(answer.deviceId)) endpoints.recordManual(answer.deviceId, connection.port, connection.address)
        }.onFailure { log(TAG, "Failed to remember LAN endpoint of ${answer.deviceId}", it) }
      }
      return connection
    } finally {
      inFlightMutex.withLock { inFlight.remove(peer.deviceId) }
    }
  }

  companion object {
    private const val TAG = "LanOverBleDiscovery"

    /** Upper bound on LAN addresses sent in, and accepted from, a BLE handshake. */
    const val MAX_LAN_HINTS = 4

    /** The LAN addresses worth putting in our BLE handshake. */
    fun lanHints(ownLanAddresses: List<String>): List<String> =
      ownLanAddresses.map { it.trim() }.filter { it.isLanHintAddress() }.distinct().take(MAX_LAN_HINTS)
  }
}

/** A dialable, non-tailnet IPv4 literal (no loopback, link-local, IPv6 or CGNAT). */
internal fun String.isLanHintAddress(): Boolean {
  val octets = split('.')
  if (octets.size != 4) return false
  if (octets.any { o -> o.isEmpty() || o.length > 3 || o.any { it !in '0'..'9' } || o.toInt() > 255 }) return false
  val first = octets[0].toInt()
  val second = octets[1].toInt()
  if (first == 0 || first == 127 || first >= 224) return false
  if (first == 169 && second == 254) return false
  return isReachableAddress()
}
