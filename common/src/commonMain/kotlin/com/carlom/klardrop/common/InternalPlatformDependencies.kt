package com.carlom.klardrop.common

import com.carlom.klardrop.common.ble.BleTransport
import com.carlom.klardrop.common.connectivity.ConnectivityRestrictionMonitor
import com.carlom.klardrop.common.database.DriverFactory
import com.carlom.klardrop.common.features.ClipboardReaderWriter
import com.carlom.klardrop.common.features.ConnectionInfoJoiner
import com.carlom.klardrop.common.mdns.ServiceDiscoveryMdns
import com.carlom.klardrop.common.network.NetworkLifecycleMonitor
import com.carlom.klardrop.common.notifications.ForegroundState
import com.carlom.klardrop.common.notifications.Notifier
import com.carlom.klardrop.common.permissions.PermissionsMonitor
import com.carlom.klardrop.common.trust.TrustStorage
import com.carlom.klardrop.common.utils.DeviceType
import com.carlom.klardrop.common.utils.OsType
import kotlinx.io.files.Path

public expect class InternalPlatformDependencies {
  internal fun getDownloadStoragePath(): Path
  internal fun serviceDiscoveryMdns(): ServiceDiscoveryMdns
  internal fun networkLifecycleMonitor(): NetworkLifecycleMonitor
  internal fun lanAddressSelector(): com.carlom.klardrop.common.qrshare.LanAddressSelector
  internal fun permissionsMonitor(): PermissionsMonitor
  internal fun connectivityRestrictionMonitor(): ConnectivityRestrictionMonitor
  internal fun notifier(): Notifier
  internal fun foregroundState(): ForegroundState
  internal fun bleTransport(): BleTransport
  internal fun clipboardReaderWriter(): ClipboardReaderWriter
  internal fun connectionInfoJoiner(): ConnectionInfoJoiner
  internal fun driverFactory(): DriverFactory
  internal fun trustStorage(): TrustStorage
  internal suspend fun openFile(filePath: String): Boolean

  /**
   * Hand [url] to the system's URL handler — browser for http(s), mail client for
   * mailto:, etc. Returns false when the platform can't dispatch the URL (no handler
   * registered, runtime restriction, etc.) so callers can surface an error.
   */
  internal suspend fun openUrl(url: String): Boolean

  /**
   * Save the file at [tempPath] into the platform's media gallery and return a string the
   * caller can persist as the file's location (a `content://` URI on Android, a file path
   * elsewhere). When the platform doesn't expose a usable identifier — e.g. older
   * `FileKit.saveImageToGallery` paths — this returns null and the caller falls back to
   * its existing strategy (gallery save without a tracked path, etc.).
   *
   * On success the temp file SHOULD be removed by the implementation.
   */
  internal suspend fun saveMediaToGallery(tempPath: Path, mimeType: String, displayName: String): String?

  /**
   * Copy a received file into the public Downloads/klardrop folder and return a location
   * the chat can persist.
   *
   * Android is the only platform that implements this: a `content://` URI from
   * MediaStore (`RELATIVE_PATH` `Download/klardrop/`) on API 29+, or an absolute path under
   * the legacy public Download/klardrop directory on older releases. Every other platform
   * returns null so [com.carlom.klardrop.common.utils.PlatformFileSystem.moveToStorage] keeps
   * its existing gallery or filesystem save.
   *
   * Throws when Android attempts the publish and cannot finish it (missing legacy storage
   * permission, MediaStore rejection). The receive pipeline catches that, marks the transfer
   * failed, and shows the message — it does not crash the process.
   *
   * On success the temp file SHOULD be removed by the implementation.
   */
  internal suspend fun publishReceivedDownload(tempPath: Path, mimeType: String, displayName: String): String?
}

public expect object CommonPlatformDependencies {
  public fun osType(): OsType
  public fun deviceType(): DeviceType
  public fun getDeviceName(): String
}
