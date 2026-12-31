package com.carlom.klardrop.chat

import com.carlom.klardrop.common.FileManager
import com.carlom.klardrop.common.FileTransfer
import com.carlom.klardrop.common.communication.Client
import com.carlom.klardrop.common.communication.ConnectOutcome
import com.carlom.klardrop.common.communication.ConnectionsPool
import com.carlom.klardrop.common.communication.Messenger
import com.carlom.klardrop.common.communication.MessengerSendProgress
import com.carlom.klardrop.common.communication.Reachability
import com.carlom.klardrop.common.communication.message.FileMessage
import com.carlom.klardrop.common.communication.message.SendMessageRequest
import com.carlom.klardrop.common.database.File_transfers
import com.carlom.klardrop.common.features.ClipboardManager
import com.carlom.klardrop.common.persistence.ChatMessage
import com.carlom.klardrop.common.persistence.FileTransferStatus
import com.carlom.klardrop.common.persistence.MessageRepository
import com.carlom.klardrop.common.persistence.MessageType
import com.carlom.klardrop.common.persistence.SendStatus
import com.carlom.klardrop.common.receiver.MessageProgress
import com.carlom.klardrop.common.receiver.MessageReceiver
import com.carlom.klardrop.common.receiver.ReceiveMessageStatus
import com.carlom.klardrop.common.receiver.ReceiveMessageUpdate
import com.carlom.klardrop.common.utils.Coroutines
import com.carlom.klardrop.common.utils.PlatformFileSystem
import com.carlom.klardrop.common.utils.ResolvedFileData
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.name
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.io.RawSink
import kotlinx.io.RawSource
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * V8 (docs/connection-review.md, F14): the chat file bubble used to read `transferred_size` from
 * the DB, which is written 0 at insert and never updated, so the bar sat at 0% for the whole
 * transfer then jumped straight to done. These tests pin the fix at the ViewModel level: every
 * live [MessengerSendProgress.InProgress] (send) and [ReceiveMessageStatus.Progress] (receive)
 * must reach [ChatUiState.fileTransferProgress] as it's emitted — not just the terminal status via
 * `.lastOrNull()` — and the fraction must clear on terminal completion/failure.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceChatViewModelTest {

  private val dispatcher = StandardTestDispatcher()
  private val testCoroutines: Coroutines = object : Coroutines {
    override val ioDispatcher = dispatcher
    override val mainDispatcher = dispatcher
    override val cpuDispatcher = dispatcher
    override val appScope = CoroutineScope(dispatcher)
    override fun newScope() = CoroutineScope(dispatcher)
    override fun newScope(context: CoroutineContext) = CoroutineScope(dispatcher + context)
  }

  private class FakeMessenger : Messenger {
    val progress = kotlinx.coroutines.flow.MutableSharedFlow<MessengerSendProgress>(extraBufferCapacity = 8)
    var lastSendRequest: SendMessageRequest? = null

    /** What [Messenger.outgoingTransfer] reports: sends in flight regardless of who started them. */
    val outgoing = MutableStateFlow<Map<String, MessengerSendProgress>>(emptyMap())

    override fun outgoingTransfer(deviceId: String): Flow<MessengerSendProgress?> =
      outgoing.map { it[deviceId] }

    override fun send(deviceId: String, messageRequest: SendMessageRequest): Flow<MessengerSendProgress> {
      lastSendRequest = messageRequest
      return progress
    }

    override fun receive(): Flow<Pair<String, Flow<ReceiveMessageUpdate>>> = emptyFlow()
  }

  private class FakeMessageReceiver : MessageReceiver {
    private val _latestUpdates = MutableStateFlow<Map<String, ReceiveMessageUpdate>>(emptyMap())
    override val latestUpdates: StateFlow<Map<String, ReceiveMessageUpdate>> = _latestUpdates

    fun push(deviceId: String, update: ReceiveMessageUpdate) {
      _latestUpdates.update { it + (deviceId to update) }
    }

    override fun onReceiveMessage(deviceId: String) =
      MutableStateFlow(ReceiveMessageUpdate(status = ReceiveMessageStatus.Started))

    override val notifier: Flow<Pair<String, StateFlow<ReceiveMessageUpdate>>> = emptyFlow()
    override val messageReceivedNotifier: Flow<ReceiveMessageUpdate> = emptyFlow()
  }

  /** Records every [connectTo] call so dial-on-open (docs/connection-review.md, F1/F11) can be asserted. */
  private class FakeClient(private val outcome: ConnectOutcome = ConnectOutcome.Connected) : Client {
    val connectToCalls = mutableListOf<String>()

    override suspend fun connectTo(deviceId: String): ConnectOutcome {
      connectToCalls += deviceId
      return outcome
    }
  }

  /** [isAvailable] is configurable per test; every other member is unused by these tests. */
  private class FakeConnectionsPool(private val available: Boolean) : ConnectionsPool {
    override val reachability: StateFlow<Map<String, Reachability>> = MutableStateFlow(emptyMap())
    override suspend fun isAvailable(deviceId: String): Boolean = available
    override suspend fun closeAllConnections() = error("not used by this test")
    override suspend fun closeConnection(deviceId: String) = error("not used by this test")
    override fun markProbing(deviceId: String) = error("not used by this test")
    override fun markUnreachable(deviceId: String) = error("not used by this test")
  }

  private class FakeMessageRepository : MessageRepository {
    val insertCalls = mutableListOf<SendStatus>()

    override suspend fun insertMessage(
      remoteDeviceId: String,
      content: String,
      isSender: Boolean,
      messageType: MessageType,
      fileTransferId: Long?,
      isRead: Boolean,
      mimeType: String,
      messageId: Long?,
      sendStatus: SendStatus,
    ): Long {
      insertCalls += sendStatus
      return 0L
    }

    override suspend fun insertFileTransfer(
      fileName: String,
      filePath: String,
      totalSize: Long,
      status: FileTransferStatus,
      mimeType: String,
    ): Long = 0L

    override suspend fun updateFileTransferStatus(id: Long, status: FileTransferStatus) = Unit
    override suspend fun markStaleInProgressAsFailed() = Unit
    override fun getMessagesForDevice(remoteDeviceId: String, limit: Long): Flow<List<ChatMessage>> = flowOf(emptyList())
    override fun getFileTransferById(id: Long): Flow<File_transfers?> = flowOf(null)
    override suspend fun updateFileTransferFilePath(id: Long, filePath: String) = Unit
    override suspend fun markMessagesAsRead(remoteDeviceId: String) = Unit
    override suspend fun getUnreadCountForDevice(remoteDeviceId: String): Long = 0L
    override fun getAllDevicesWithUnreadCounts(): Flow<Map<String, Long>> = flowOf(emptyMap())
  }

  private class FakeFileManager : FileManager {
    override fun prepareSaveFile(fileName: String, mimeType: String): FileTransfer = error("not used by this test")
    override fun getReadStreamFrom(file: PlatformFile): RawSource = error("not used by this test")
    override suspend fun openFile(filePath: String): Boolean = true
    override suspend fun openUrl(url: String): Boolean = true
  }

  private class FakePlatformFileSystem(private val fileSize: Long) : PlatformFileSystem {
    override fun getReadStreamFrom(platformFile: PlatformFile): RawSource = error("not used by this test")
    override fun getWriteStreamTo(path: Path): RawSink = error("not used by this test")
    override fun getResolvedFileData(platformFile: PlatformFile): ResolvedFileData =
      ResolvedFileData(fileName = platformFile.name, mimeType = "application/octet-stream", fileSize = fileSize)
    override suspend fun prepareFileForSending(platformFile: PlatformFile) = error("not used by this test")
    override suspend fun delete(path: Path) = Unit
    override suspend fun moveToStorage(path: Path, mimeType: String): Path? = null
    override fun getTempStoragePath(): Path = Path("/tmp")
    override fun getInternalStoragePath(): Path = Path("/tmp")
    override suspend fun openFile(filePath: String): Boolean = true
    override suspend fun openUrl(url: String): Boolean = true
  }

  /** Resolving the picked file blows up — simulates a revoked content:// grant or a deleted file. */
  private class ThrowingPlatformFileSystem : PlatformFileSystem {
    override fun getReadStreamFrom(platformFile: PlatformFile): RawSource = error("not used by this test")
    override fun getWriteStreamTo(path: Path): RawSink = error("not used by this test")
    override fun getResolvedFileData(platformFile: PlatformFile): ResolvedFileData =
      throw IllegalStateException("file is gone")
    override suspend fun prepareFileForSending(platformFile: PlatformFile) = error("not used by this test")
    override suspend fun delete(path: Path) = Unit
    override suspend fun moveToStorage(path: Path, mimeType: String): Path? = null
    override fun getTempStoragePath(): Path = Path("/tmp")
    override fun getInternalStoragePath(): Path = Path("/tmp")
    override suspend fun openFile(filePath: String): Boolean = true
    override suspend fun openUrl(url: String): Boolean = true
  }

  private fun buildViewModel(
    messenger: Messenger,
    messageReceiver: MessageReceiver,
    deviceId: String = "dev00001",
    client: Client = FakeClient(),
    connectionsPool: ConnectionsPool = FakeConnectionsPool(available = true),
    messageRepository: FakeMessageRepository = FakeMessageRepository(),
  ) = DeviceChatViewModel(
    deviceId = deviceId,
    messageRepository = messageRepository,
    messenger = messenger,
    messageReceiver = messageReceiver,
    client = client,
    connectionsPool = connectionsPool,
    coroutines = testCoroutines,
    fileManager = FakeFileManager(),
    platformFileSystem = FakePlatformFileSystem(fileSize = 1_000L),
    clipboardManager = ClipboardManager(testCoroutines),
    reachabilitySource = MutableStateFlow(emptyMap()),
  )

  @Test
  fun sendFileMessage_exposesLiveSendProgress_thenClearsOnCompletion() = runTest(dispatcher) {
    val messenger = FakeMessenger()
    val vm = buildViewModel(messenger, FakeMessageReceiver())

    vm.sendFiles(listOf(PlatformFile(Path("/tmp", "movie.mp4"))))
    advanceUntilIdle()

    messenger.progress.emit(MessengerSendProgress.InProgress(25))
    advanceUntilIdle()
    assertEquals(0.25f, vm.uiState.value.fileTransferProgress)

    messenger.progress.emit(MessengerSendProgress.InProgress(50))
    advanceUntilIdle()
    assertEquals(0.5f, vm.uiState.value.fileTransferProgress)

    messenger.progress.emit(MessengerSendProgress.InProgress(100))
    advanceUntilIdle()
    assertEquals(1.0f, vm.uiState.value.fileTransferProgress)

    messenger.progress.emit(MessengerSendProgress.Completed)
    advanceUntilIdle()
    assertNull(
      vm.uiState.value.fileTransferProgress,
      "fileTransferProgress must clear once the send completes",
    )
  }

  @Test
  fun sendFileMessage_clearsLiveProgress_onError() = runTest(dispatcher) {
    val messenger = FakeMessenger()
    val vm = buildViewModel(messenger, FakeMessageReceiver())

    vm.sendFiles(listOf(PlatformFile(Path("/tmp", "movie.mp4"))))
    advanceUntilIdle()

    messenger.progress.emit(MessengerSendProgress.InProgress(60))
    advanceUntilIdle()
    assertEquals(0.6f, vm.uiState.value.fileTransferProgress)

    messenger.progress.emit(MessengerSendProgress.Error("transport died"))
    advanceUntilIdle()
    assertNull(
      vm.uiState.value.fileTransferProgress,
      "fileTransferProgress must clear once the send fails",
    )
    assertEquals("Failed to send message: transport died", vm.uiState.value.error)
  }

  /**
   * Android: swiping the app away destroys the screen, but the foreground service keeps the process
   * (and the send) alive. Reopening the chat builds a new ViewModel that never called send(), so it
   * must pick the transfer up from the messenger or the bubble sits idle until it finishes.
   */
  @Test
  fun reopenedChat_showsProgressOfSendAlreadyInFlight_thenClears() = runTest(dispatcher) {
    val messenger = FakeMessenger()
    val deviceId = "dev00001"
    messenger.outgoing.value = mapOf(deviceId to MessengerSendProgress.InProgress(40, 400, 1_000))

    val reopened = buildViewModel(messenger, FakeMessageReceiver(), deviceId)
    val otherChat = buildViewModel(messenger, FakeMessageReceiver(), "dev00002")
    advanceUntilIdle()
    assertTrue(reopened.uiState.value.fileTransferActive)
    assertEquals(0.4f, reopened.uiState.value.fileTransferProgress)

    messenger.outgoing.value = mapOf(deviceId to MessengerSendProgress.InProgress(70, 700, 1_000))
    advanceUntilIdle()
    assertEquals(0.7f, reopened.uiState.value.fileTransferProgress)
    assertFalse(otherChat.uiState.value.fileTransferActive, "another device's send must not leak into this chat")

    messenger.outgoing.value = emptyMap()
    advanceUntilIdle()
    assertFalse(reopened.uiState.value.fileTransferActive)
    assertNull(reopened.uiState.value.fileTransferProgress)
  }

  @Test
  fun reopenedChat_showsAwaitingRecipient_forSendAlreadyInFlight() = runTest(dispatcher) {
    val messenger = FakeMessenger()
    messenger.outgoing.value = mapOf("dev00001" to MessengerSendProgress.AwaitingRecipient)

    val vm = buildViewModel(messenger, FakeMessageReceiver())
    advanceUntilIdle()

    assertTrue(vm.uiState.value.fileTransferActive)
    assertEquals("Waiting for the recipient to accept…", vm.uiState.value.fileTransferStatusText)
  }

  /** A send started from the reopened chat owns the UI; the older one takes it back afterwards. */
  @Test
  fun reopenedChat_ownSendTakesPrecedence_thenResumesOlderTransfer() = runTest(dispatcher) {
    val messenger = FakeMessenger()
    messenger.outgoing.value = mapOf("dev00001" to MessengerSendProgress.InProgress(40))
    val vm = buildViewModel(messenger, FakeMessageReceiver())
    advanceUntilIdle()

    vm.sendFiles(listOf(PlatformFile(Path("/tmp", "second.mp4"))))
    advanceUntilIdle()
    assertEquals("Preparing to send…", vm.uiState.value.fileTransferStatusText)

    messenger.progress.emit(MessengerSendProgress.InProgress(10))
    messenger.outgoing.value = mapOf("dev00001" to MessengerSendProgress.InProgress(50))
    advanceUntilIdle()
    assertEquals(0.1f, vm.uiState.value.fileTransferProgress, "two sends must not fight over one bar")

    messenger.progress.emit(MessengerSendProgress.Completed)
    advanceUntilIdle()
    assertEquals(0.5f, vm.uiState.value.fileTransferProgress)
  }

  @Test
  fun incomingFileProgress_updatesUiState_thenClearsOnCompletion() = runTest(dispatcher) {
    val messageReceiver = FakeMessageReceiver()
    val deviceId = "dev00001"
    val vm = buildViewModel(FakeMessenger(), messageReceiver, deviceId)
    advanceUntilIdle() // let the init collector subscribe to latestUpdates

    val header = FileMessage(fileName = "photo.jpg", fileSize = 1_000L, mimeType = "image/jpeg")

    messageReceiver.push(deviceId, ReceiveMessageUpdate(status = ReceiveMessageStatus.Progress(listOf(MessageProgress(header, 40)))))
    advanceUntilIdle()
    assertEquals(0.4f, vm.uiState.value.fileTransferProgress)

    messageReceiver.push(deviceId, ReceiveMessageUpdate(status = ReceiveMessageStatus.Progress(listOf(MessageProgress(header, 90)))))
    advanceUntilIdle()
    assertEquals(0.9f, vm.uiState.value.fileTransferProgress)

    messageReceiver.push(deviceId, ReceiveMessageUpdate(status = ReceiveMessageStatus.Completed))
    advanceUntilIdle()
    assertNull(
      vm.uiState.value.fileTransferProgress,
      "fileTransferProgress must clear once the receive completes",
    )
  }

  /**
   * The phases with no percentage — dialing the peer, and waiting for the recipient to accept —
   * must still read as "a transfer is happening". Reporting them as a 0% fraction is what made
   * the bar look frozen; they are now `fileTransferActive` with a null fraction, which the UIs
   * render as an indeterminate bar plus a status strip.
   */
  @Test
  fun sendFileMessage_fractionlessPhases_stayActiveWithStatusText() = runTest(dispatcher) {
    val messenger = FakeMessenger()
    val vm = buildViewModel(messenger, FakeMessageReceiver())

    vm.sendFiles(listOf(PlatformFile(Path("/tmp", "movie.mp4"))))
    advanceUntilIdle()

    // Optimistic state set the instant the user hits send — before any bubble exists.
    assertTrue(vm.uiState.value.fileTransferActive)
    assertNull(vm.uiState.value.fileTransferProgress)
    assertNotNull(vm.uiState.value.fileTransferStatusText)

    messenger.progress.emit(MessengerSendProgress.Pending)
    advanceUntilIdle()
    assertTrue(vm.uiState.value.fileTransferActive)
    assertNull(vm.uiState.value.fileTransferProgress)
    assertEquals("Connecting…", vm.uiState.value.fileTransferStatusText)

    messenger.progress.emit(MessengerSendProgress.AwaitingRecipient)
    advanceUntilIdle()
    assertTrue(vm.uiState.value.fileTransferActive)
    assertNull(vm.uiState.value.fileTransferProgress)
    assertEquals("Waiting for the recipient to accept…", vm.uiState.value.fileTransferStatusText)

    // Once bytes flow the status strip goes away and the fraction takes over.
    messenger.progress.emit(MessengerSendProgress.InProgress(30))
    advanceUntilIdle()
    assertEquals(0.3f, vm.uiState.value.fileTransferProgress)
    assertNull(vm.uiState.value.fileTransferStatusText)

    messenger.progress.emit(MessengerSendProgress.Completed)
    advanceUntilIdle()
    assertFalse(vm.uiState.value.fileTransferActive)
    assertNull(vm.uiState.value.fileTransferStatusText)
  }

  /**
   * The optimistic "Preparing to send…" state is set before the file is even resolved, so every
   * early-out has to clear it — otherwise the status strip stays up forever on a file that was
   * never sent.
   */
  @Test
  fun sendFiles_unresolvableFile_clearsOptimisticTransferState() = runTest(dispatcher) {
    val vm = DeviceChatViewModel(
      deviceId = "dev00001",
      messageRepository = FakeMessageRepository(),
      messenger = FakeMessenger(),
      messageReceiver = FakeMessageReceiver(),
      client = FakeClient(),
      connectionsPool = FakeConnectionsPool(available = true),
      coroutines = testCoroutines,
      fileManager = FakeFileManager(),
      platformFileSystem = ThrowingPlatformFileSystem(),
      clipboardManager = ClipboardManager(testCoroutines),
      reachabilitySource = MutableStateFlow(emptyMap()),
    )

    vm.sendFiles(listOf(PlatformFile(Path("/tmp", "gone.mp4"))))
    advanceUntilIdle()

    assertFalse(vm.uiState.value.fileTransferActive, "a file that never sends must not leave the UI 'transferring'")
    assertNull(vm.uiState.value.fileTransferStatusText)
    assertNull(vm.uiState.value.fileTransferProgress)
  }

  @Test
  fun incomingFileProgress_forADifferentDevice_isIgnored() = runTest(dispatcher) {
    val messageReceiver = FakeMessageReceiver()
    val vm = buildViewModel(FakeMessenger(), messageReceiver, deviceId = "dev00001")
    advanceUntilIdle()

    val header = FileMessage(fileName = "photo.jpg", fileSize = 1_000L, mimeType = "image/jpeg")
    messageReceiver.push("some-other-device", ReceiveMessageUpdate(status = ReceiveMessageStatus.Progress(listOf(MessageProgress(header, 40)))))
    advanceUntilIdle()

    assertNull(vm.uiState.value.fileTransferProgress)
  }

  /**
   * Fix 6 (docs/connection-review.md, "dial-on-open", F1/F11): opening the chat screen for a
   * device that isn't currently pooled should nudge exactly one connect attempt, so the user
   * doesn't stare at "Connecting" until the eager connector's cooldown or some other trigger
   * happens to fire.
   */
  @Test
  fun init_unpooledDevice_triggersExactlyOneConnectAttempt() = runTest(dispatcher) {
    val deviceId = "dev00001"
    val client = FakeClient()
    val vm = buildViewModel(
      FakeMessenger(),
      FakeMessageReceiver(),
      deviceId = deviceId,
      client = client,
      connectionsPool = FakeConnectionsPool(available = false),
    )
    advanceUntilIdle()

    assertEquals(listOf(deviceId), client.connectToCalls)
    vm.onDispose()
  }

  @Test
  fun init_pooledDevice_triggersNoConnectAttempt() = runTest(dispatcher) {
    val client = FakeClient()
    val vm = buildViewModel(
      FakeMessenger(),
      FakeMessageReceiver(),
      client = client,
      connectionsPool = FakeConnectionsPool(available = true),
    )
    advanceUntilIdle()

    assertEquals(emptyList(), client.connectToCalls)
    vm.onDispose()
  }

  /**
   * Text send used to wait on `.lastOrNull()` and paint nothing until the peer came online.
   * The composer-clear + empty chat read as a dead app. Connecting chrome must appear on
   * the send tap, before any terminal Messenger emission, and without a second DB row.
   */
  @Test
  fun sendTextMessage_showsConnectingImmediately_andDoesNotPersistADuplicateRow() = runTest(dispatcher) {
    val messenger = FakeMessenger()
    val repository = FakeMessageRepository()
    val vm = buildViewModel(messenger, FakeMessageReceiver(), messageRepository = repository)

    vm.sendTextMessage("hello from chat")
    advanceUntilIdle()

    assertTrue(vm.uiState.value.fileTransferActive, "send tap must mark the chat as working immediately")
    assertNull(vm.uiState.value.fileTransferProgress, "text must not pin a file progress bar")
    assertEquals("Connecting…", vm.uiState.value.fileTransferStatusText)
    assertTrue(
      repository.insertCalls.isEmpty(),
      "ViewModel must not insert a TEXT row — Messenger.send owns the single SENDING bubble (F12/F13); got ${repository.insertCalls}",
    )

    messenger.progress.emit(MessengerSendProgress.Pending)
    advanceUntilIdle()
    assertEquals("Connecting…", vm.uiState.value.fileTransferStatusText)
    assertTrue(vm.uiState.value.fileTransferActive)

    messenger.progress.emit(MessengerSendProgress.Completed)
    advanceUntilIdle()
    assertFalse(vm.uiState.value.fileTransferActive)
    assertNull(vm.uiState.value.fileTransferStatusText)
    assertTrue(repository.insertCalls.isEmpty(), "Completed must not cause the VM to persist either")
  }

  @Test
  fun sendTextMessage_clearsConnecting_onError() = runTest(dispatcher) {
    val messenger = FakeMessenger()
    val vm = buildViewModel(messenger, FakeMessageReceiver())

    vm.sendTextMessage("never arrives")
    advanceUntilIdle()
    assertTrue(vm.uiState.value.fileTransferActive)

    messenger.progress.emit(MessengerSendProgress.Error("peer gone"))
    advanceUntilIdle()
    assertFalse(vm.uiState.value.fileTransferActive)
    assertNull(vm.uiState.value.fileTransferStatusText)
    assertEquals("Failed to send message: peer gone", vm.uiState.value.error)
  }

  /**
   * Incoming Started used to be ignored so a trusted text receive (and the first inbound
   * connection) looked like an idle chat until Completed wrote the bubble. Surface it as a
   * short Receiving line, not a file fraction, and clear it on the terminal status.
   */
  @Test
  fun incomingStarted_showsReceivingStrip_withoutFileFraction() = runTest(dispatcher) {
    val messageReceiver = FakeMessageReceiver()
    val deviceId = "dev00001"
    val vm = buildViewModel(FakeMessenger(), messageReceiver, deviceId)
    advanceUntilIdle()

    messageReceiver.push(deviceId, ReceiveMessageUpdate(status = ReceiveMessageStatus.Started))
    advanceUntilIdle()

    assertTrue(vm.uiState.value.fileTransferActive)
    assertEquals("Receiving…", vm.uiState.value.fileTransferStatusText)
    assertNull(vm.uiState.value.fileTransferProgress, "Started must not flash a file progress bar")

    messageReceiver.push(deviceId, ReceiveMessageUpdate(status = ReceiveMessageStatus.Completed))
    advanceUntilIdle()
    assertFalse(vm.uiState.value.fileTransferActive)
    assertNull(vm.uiState.value.fileTransferStatusText)
  }

  @Test
  fun incomingStarted_clearsReceivingStrip_onFailed() = runTest(dispatcher) {
    val messageReceiver = FakeMessageReceiver()
    val deviceId = "dev00001"
    val vm = buildViewModel(FakeMessenger(), messageReceiver, deviceId)
    advanceUntilIdle()

    messageReceiver.push(deviceId, ReceiveMessageUpdate(status = ReceiveMessageStatus.Started))
    advanceUntilIdle()
    assertEquals("Receiving…", vm.uiState.value.fileTransferStatusText)

    messageReceiver.push(deviceId, ReceiveMessageUpdate(status = ReceiveMessageStatus.Failed("sink exploded")))
    advanceUntilIdle()
    assertFalse(vm.uiState.value.fileTransferActive, "a failed receive must not pin Receiving… forever")
    assertNull(vm.uiState.value.fileTransferStatusText)
  }

  @Test
  fun pendingAuthorization_isExposedOnChat_notOnlyDiscovery() = runTest(dispatcher) {
    val messageReceiver = FakeMessageReceiver()
    val deviceId = "dev00001"
    val vm = buildViewModel(FakeMessenger(), messageReceiver, deviceId)
    // WhileSubscribed only starts the mapped flow once collected — same as the chat screen.
    backgroundScope.launch { vm.pendingAuth.collect { } }
    advanceUntilIdle()

    messageReceiver.push(
      deviceId,
      ReceiveMessageUpdate(status = ReceiveMessageStatus.PendingAuthorization { }),
    )
    advanceUntilIdle()

    assertTrue(
      vm.pendingAuth.value?.status is ReceiveMessageStatus.PendingAuthorization,
      "untrusted incoming must surface on the chat screen via latestUpdates, not only discovery",
    )
  }
}
