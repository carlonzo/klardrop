package com.carlom.klardrop.common.discovery

import com.carlom.klardrop.common.ble.BleTransport
import com.carlom.klardrop.common.mdns.ServiceDiscoveryMdns
import com.carlom.klardrop.common.network.NetworkLifecycleMonitor
import com.carlom.klardrop.common.persistence.KlardropProperties
import com.carlom.klardrop.common.persistence.LocalPropertiesRepository
import com.carlom.klardrop.common.utils.Coroutines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

class DiscoveryJobLeakTest {

  /** Concurrent browse restarts must not orphan a job that stopBrowsing() can no longer reach. */
  @Test
  fun concurrentBrowseStartsLeaveNothingBehindAfterStop() {
    val coroutines = RealCoroutines()
    val network = DiscoveryNetwork(
      coroutines,
      VisibleDevicesStub(),
      ServiceDiscoveryMdns(),
      NearbyShareDiscoveryUtils(),
      KlardropDiscoveryUtils(),
      CurrentDeviceProvider(FixedProperties()),
      BleTransport(),
      NetworkLifecycleMonitor(),
    )
    val scopeJob = coroutines.scopeJob!!
    fun live() = scopeJob.children.count { it.isActive }
    val baseline = live() // the network lifecycle subscription

    try {
      repeat(50) {
        val barrier = CyclicBarrier(8)
        List(8) { i ->
          thread {
            barrier.await()
            if (i % 2 == 0) network.discoveryKlardropDevices() else network.requestKlardropDiscoveryRefresh("test")
          }
        }.forEach { it.join() }
      }
      network.stopBrowsing()

      val deadline = System.currentTimeMillis() + 30_000
      while (live() > baseline && System.currentTimeMillis() < deadline) Thread.sleep(50)
      assertEquals(baseline, live(), "orphaned jobs survived stopBrowsing()")
    } finally {
      scopeJob.cancel()
    }
  }
}

private class RealCoroutines : Coroutines {
  var scopeJob: Job? = null
  override fun newScope(): CoroutineScope = CoroutineScope(Dispatchers.IO)
  override fun newScope(context: CoroutineContext): CoroutineScope {
    scopeJob = context[Job]
    return CoroutineScope(context)
  }
  override val appScope = CoroutineScope(Dispatchers.IO)
  override val ioDispatcher = Dispatchers.IO
  override val mainDispatcher = Dispatchers.IO
  override val cpuDispatcher = Dispatchers.Default
}

private class FixedProperties : LocalPropertiesRepository {
  override val properties = MutableStateFlow(KlardropProperties(deviceId = "selfselfself"))
  override suspend fun getProperty(): KlardropProperties = properties.first()
  override suspend fun save(properties: KlardropProperties) { this.properties.value = properties }
  override suspend fun saveCustomDeviceName(customDeviceName: String?) = Unit
  override suspend fun saveBackgroundDiscoveryEnabled(enabled: Boolean) = Unit
}
