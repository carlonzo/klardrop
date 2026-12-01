package com.carlom.klardrop.common.discovery

import FakeLocalPropertiesRepository
import TestCoroutines
import com.carlom.klardrop.common.communication.message.HandshakeMessage
import com.carlom.klardrop.common.persistence.KnownEndpoint
import com.carlom.klardrop.common.persistence.KnownEndpointsRepository
import com.carlom.klardrop.common.utils.DeviceType
import com.carlom.klardrop.common.utils.OsType
import io.ktor.network.sockets.InetSocketAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LanOverBleDiscoveryTest {

  private val defaultPort = 47470

  private class Visible(initial: List<DiscoveryDevice> = emptyList()) : VisibleDevices {
    private val flow = MutableStateFlow(initial.associateBy { it.deviceInfo.deviceId })
    val added = mutableListOf<Pair<DeviceInfo, DeviceConnection>>()
    override val visibleDevices: StateFlow<Map<String, DiscoveryDevice>> = flow
    override suspend fun onNewDeviceVisible(deviceInfo: DeviceInfo, deviceConnection: DeviceConnection) {
      added += deviceInfo to deviceConnection
    }
    override fun isDeviceVisible(deviceId: String) = deviceId in flow.value
    override fun getDevice(deviceId: String) = flow.value[deviceId]
    override fun cachedNameFor(deviceId: String): String? = null
    override fun touchLastSeen(deviceId: String) = Unit
    override fun onDeviceLost(deviceId: String) = Unit
    override fun onDeviceLost(deviceId: String, deviceConnectionToRemove: DeviceConnection) = Unit
    override fun findDeviceByAddress(address: InetSocketAddress): DiscoveryDevice? = null
    override fun invalidateKlardropEndpoint(deviceId: String, address: String, port: Int) = Unit
  }

  private class Endpoints : KnownEndpointsRepository {
    val manual = mutableListOf<Triple<String, Int, String>>()
    override suspend fun endpoints(): Map<String, KnownEndpoint> = emptyMap()
    override suspend fun record(deviceId: String, port: Int, tailnetAddresses: List<String>) = Unit
    override suspend fun recordManual(deviceId: String, port: Int, lanAddress: String) {
      manual += Triple(deviceId, port, lanAddress)
    }
    override suspend fun fallbackListenPort() = 0
    override suspend fun saveFallbackListenPort(port: Int) = Unit
  }

  /** Peers that answer, keyed by "address:port". Records every probe attempt. */
  private class Probes(private val answers: Map<String, HandshakeMessage>) {
    val attempts = mutableListOf<String>()
    suspend fun probe(address: String, port: Int): HandshakeMessage? {
      attempts += "$address:$port"
      return answers["$address:$port"]
    }
  }

  private fun handshake(id: String, listenPort: Int = defaultPort, lan: List<String> = emptyList()) = HandshakeMessage(
    deviceId = id, deviceName = "Phone $id", osType = OsType.ANDROID, deviceType = DeviceType.MOBILE,
    supportsEncryption = true, listenPort = listenPort, lanAddresses = lan,
  )

  private fun discovery(
    probes: Probes,
    visible: Visible = Visible(),
    endpoints: KnownEndpointsRepository? = Endpoints(),
    ownLan: List<String> = listOf("192.168.1.5"),
    trusted: Set<String> = setOf("peer0001"),
  ) = LanOverBleDiscovery(
    coroutines = TestCoroutines(),
    visibleDevices = visible,
    currentDeviceProvider = CurrentDeviceProvider(FakeLocalPropertiesRepository("selfid01")),
    defaultPort = defaultPort,
    probe = probes::probe,
    ownLanAddresses = { ownLan },
    knownEndpoints = endpoints,
    isTrusted = { it in trusted },
  )

  @Test
  fun addsALanEndpointWhenTheBlePeerAnswersOnItsHintedAddress() = runTest {
    val probes = Probes(mapOf("192.168.1.20:47470" to handshake("peer0001")))
    val visible = Visible()
    val endpoints = Endpoints()

    val found = discovery(probes, visible, endpoints)
      .probeLanHints(handshake("peer0001", lan = listOf("192.168.1.20")))

    assertEquals(DeviceConnection.KlardropConnection("192.168.1.20", 47470), found)
    assertEquals(1, visible.added.size)
    val (info, connection) = visible.added.single()
    assertEquals("peer0001", info.deviceId)
    assertEquals("Phone peer0001", info.name)
    assertEquals(OsType.ANDROID, info.osType)
    assertEquals(DeviceConnection.KlardropConnection("192.168.1.20", 47470), connection)
    assertEquals(listOf(Triple("peer0001", 47470, "192.168.1.20")), endpoints.manual)
  }

  @Test
  fun doesNotRememberTheLanAddressOfAnUnpairedPeer() = runTest {
    val probes = Probes(mapOf("192.168.1.20:47470" to handshake("peer0001")))
    val visible = Visible()
    val endpoints = Endpoints()

    discovery(probes, visible, endpoints, trusted = emptySet())
      .probeLanHints(handshake("peer0001", lan = listOf("192.168.1.20")))

    // Still usable for this session, but never persisted for the background re-probe.
    assertEquals(1, visible.added.size)
    assertTrue(endpoints.manual.isEmpty())
  }

  @Test
  fun ignoresAnAnswerFromADifferentDevice() = runTest {
    // A host on the LAN answers, but it isn't the device we met over BLE.
    val probes = Probes(mapOf("192.168.1.20:47470" to handshake("stranger")))
    val visible = Visible()

    val found = discovery(probes, visible).probeLanHints(handshake("peer0001", lan = listOf("192.168.1.20")))

    assertNull(found)
    assertTrue(visible.added.isEmpty())
  }

  @Test
  fun onlyProbesAddressesOnOneOfOurNetworks() = runTest {
    val probes = Probes(emptyMap())

    discovery(probes, ownLan = listOf("192.168.1.5"))
      .probeLanHints(handshake("peer0001", lan = listOf("10.0.0.7", "172.16.4.2", "192.168.7.9")))

    // 192.168.7.9 shares 192.168.x.x with us; the others are on networks we aren't on.
    assertEquals(listOf("192.168.7.9:47470"), probes.attempts)
  }

  @Test
  fun probesNothingWithoutALanAddressOfOurOwn() = runTest {
    val probes = Probes(emptyMap())

    val found = discovery(probes, ownLan = emptyList())
      .probeLanHints(handshake("peer0001", lan = listOf("192.168.1.20")))

    assertNull(found)
    assertTrue(probes.attempts.isEmpty())
  }

  @Test
  fun dropsLoopbackTailnetLinkLocalAndMalformedHints() = runTest {
    val probes = Probes(emptyMap())

    discovery(probes, ownLan = listOf("192.168.1.5", "100.64.0.1", "127.0.0.1", "169.254.3.3"))
      .probeLanHints(
        handshake(
          "peer0001",
          lan = listOf("127.0.0.2", "100.64.0.9", "169.254.1.1", "fe80::1", "192.168.1.999", "not-an-ip", "192.168.1.5"),
        ),
      )

    // Our own address (192.168.1.5) is skipped too.
    assertTrue(probes.attempts.isEmpty(), "unexpected probes: ${probes.attempts}")
  }

  @Test
  fun triesTheAdvertisedPortThenTheDefaultOne() = runTest {
    val probes = Probes(mapOf("192.168.1.20:47470" to handshake("peer0001", listenPort = 0)))

    val found = discovery(probes)
      .probeLanHints(handshake("peer0001", listenPort = 50001, lan = listOf("192.168.1.20")))

    assertEquals(listOf("192.168.1.20:50001", "192.168.1.20:47470"), probes.attempts)
    assertEquals(DeviceConnection.KlardropConnection("192.168.1.20", 47470), found)
  }

  @Test
  fun prefersThePeersFirstAddressWhenSeveralAnswer() = runTest {
    val probes = Probes(
      mapOf(
        "192.168.1.30:47470" to handshake("peer0001"),
        "192.168.1.20:47470" to handshake("peer0001"),
      ),
    )
    val visible = Visible()

    discovery(probes, visible).probeLanHints(handshake("peer0001", lan = listOf("192.168.1.20", "192.168.1.30")))

    assertEquals(DeviceConnection.KlardropConnection("192.168.1.20", 47470), visible.added.single().second)
  }

  @Test
  fun capsTheNumberOfHintsProbed() = runTest {
    val probes = Probes(emptyMap())

    discovery(probes).probeLanHints(handshake("peer0001", lan = (10..20).map { "192.168.1.$it" }))

    assertEquals(LanOverBleDiscovery.MAX_LAN_HINTS, probes.attempts.size)
  }

  @Test
  fun skipsProbingWhenTheDeviceAlreadyHasThatLanEndpoint() = runTest {
    val probes = Probes(emptyMap())
    val existing = DeviceConnection.KlardropConnection("192.168.1.20", 47470)
    val visible = Visible(
      listOf(
        DiscoveryDevice(
          deviceInfo = DeviceInfo("peer0001", "Phone", DeviceType.MOBILE, OsType.ANDROID),
          deviceConnections = listOf(DeviceConnection.BleConnection("AA:BB"), existing),
          lastSeenTimestamp = 0,
        ),
      ),
    )

    val found = discovery(probes, visible).probeLanHints(handshake("peer0001", lan = listOf("192.168.1.20")))

    assertEquals(existing, found)
    assertTrue(probes.attempts.isEmpty())
    assertTrue(visible.added.isEmpty())
  }

  @Test
  fun ignoresOurOwnHandshake() = runTest {
    val probes = Probes(emptyMap())

    assertNull(discovery(probes).probeLanHints(handshake("selfid01", lan = listOf("192.168.1.20"))))
    assertTrue(probes.attempts.isEmpty())
  }

  @Test
  fun worksWithoutAnEndpointsRepository() = runTest {
    val probes = Probes(mapOf("192.168.1.20:47470" to handshake("peer0001")))
    val visible = Visible()

    discovery(probes, visible, endpoints = null).probeLanHints(handshake("peer0001", lan = listOf("192.168.1.20")))

    assertEquals(1, visible.added.size)
  }

  @Test
  fun lanHintsKeepOnlyDialableLanAddresses() {
    assertEquals(
      listOf("192.168.1.5", "10.0.0.2"),
      LanOverBleDiscovery.lanHints(listOf("192.168.1.5", " 10.0.0.2 ", "127.0.0.1", "100.64.0.1", "fe80::1", "192.168.1.5")),
    )
    assertEquals(4, LanOverBleDiscovery.lanHints((1..9).map { "10.0.0.$it" }).size)
  }

  @Test
  fun lanHintAddressValidation() {
    assertTrue("192.168.1.5".isLanHintAddress())
    assertTrue("10.1.2.3".isLanHintAddress())
    assertFalse("0.0.0.0".isLanHintAddress())
    assertFalse("127.0.0.1".isLanHintAddress())
    assertFalse("169.254.1.1".isLanHintAddress())
    assertFalse("224.0.0.251".isLanHintAddress())
    assertFalse("100.100.1.1".isLanHintAddress())
    assertFalse("192.168.1".isLanHintAddress())
    assertFalse("192.168.1.256".isLanHintAddress())
    assertFalse("::1".isLanHintAddress())
  }
}
