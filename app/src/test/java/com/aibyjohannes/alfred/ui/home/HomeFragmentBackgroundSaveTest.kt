package com.aibyjohannes.alfred.ui.home

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.aibyjohannes.alfred.R
import com.aibyjohannes.alfred.core.model.ChatStreamEvent
import com.aibyjohannes.alfred.core.model.ChatTurnResult
import com.aibyjohannes.alfred.core.model.CoreChatMessage
import com.aibyjohannes.alfred.core.model.CoreChatMessageKind
import com.aibyjohannes.alfred.data.ApiKeyStore
import com.aibyjohannes.alfred.data.ChatRepository
import com.aibyjohannes.alfred.data.api.ChatMessage
import com.aibyjohannes.alfred.data.local.ConversationMessageDraft
import com.aibyjohannes.alfred.data.local.ConversationStore
import com.aibyjohannes.alfred.data.local.ConversationSummary
import com.aibyjohannes.alfred.data.local.WorkspaceSummary
import io.mockk.coEvery
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.LooperMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HomeFragmentBackgroundSaveTest {
    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val mainDispatcher = StandardTestDispatcher()
    private val saveScheduler = TestCoroutineScheduler()
    private val saveDispatcher = StandardTestDispatcher(saveScheduler)

    private val apiKeyStore: ApiKeyStore = mockk(relaxed = true)
    private val repository: ChatRepository = mockk(relaxed = true)
    private val conversationStore: ConversationStore = mockk(relaxed = true)
    private lateinit var controller: ActivityController<SaveHostActivity>
    private lateinit var activity: SaveHostActivity
    private lateinit var fragment: HomeFragment
    private lateinit var viewModel: HomeViewModel

    class SaveHostActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_Alfred_NoActionBar)
            super.onCreate(savedInstanceState)
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        every { apiKeyStore.hasApiKey() } returns true
        every { conversationStore.storageIdentity } returns null
        val workspace = WorkspaceSummary("workspace", "Personal")
        val conversation = ConversationSummary("conversation", "Chat", 1L)
        coEvery { conversationStore.getOrCreateActiveWorkspace() } returns workspace
        coEvery { conversationStore.listWorkspaces() } returns listOf(workspace)
        coEvery { conversationStore.observeConversations(any()) } returns flowOf(listOf(conversation))
        coEvery { conversationStore.getOrCreateActiveConversation() } returns conversation
        coEvery { conversationStore.listConversations() } returns listOf(conversation)
        coEvery { conversationStore.loadMessages("conversation") } returns emptyList()

        controller = Robolectric.buildActivity(SaveHostActivity::class.java).setup()
        activity = controller.get()
        ApiKeyStore(activity).saveCostConfirmation(false)
        viewModel = ViewModelProvider(activity, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                HomeViewModel(mainDispatcher, saveDispatcher) as T
        })[HomeViewModel::class.java]
        viewModel.initialize(apiKeyStore, repository, conversationStore)
        settleMain()
        fragment = HomeFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()
        settleMain()
    }

    @After
    fun tearDown() {
        try {
            controller.pause().stop().destroy()
            saveScheduler.advanceUntilIdle()
            mainDispatcher.scheduler.advanceUntilIdle()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `slow save after multi-step turn unlocks message box immediately for typing and queued send`() {
        val firstSaveStarted = CompletableDeferred<Unit>()
        val releaseFirstSave = CompletableDeferred<Unit>()
        var saveCalls = 0
        coEvery { conversationStore.appendMessages(any(), any()) } coAnswers {
            saveCalls++
            if (saveCalls == 1) {
                firstSaveStarted.complete(Unit)
                releaseFirstSave.await()
            }
        }
        every { repository.streamMessage("First multi-step prompt", any(), any(), any(), any(), any()) } returns flowOf(
            ChatStreamEvent.PassStarted(0),
            ChatStreamEvent.ToolCallRequested(0, toolCallId = "call-1", name = "WebSearchTool", argumentsJson = "{}"),
            ChatStreamEvent.ToolResultAvailable(0, toolCallId = "call-1", name = "WebSearchTool", result = "ok", isError = false),
            ChatStreamEvent.PassStarted(1),
            ChatStreamEvent.Completed(
                ChatTurnResult(
                    content = "First answer",
                    toolCalls = emptyList(),
                    intermediateMessages = listOf(
                        CoreChatMessage(
                            role = ChatMessage.ROLE_ASSISTANT,
                            content = "{}",
                            kind = CoreChatMessageKind.TOOL_CALL,
                            turnId = "t1",
                            toolCallId = "call-1",
                            toolName = "WebSearchTool",
                            toolArgumentsJson = "{}",
                            searchable = false
                        ),
                        CoreChatMessage(
                            role = ChatMessage.ROLE_TOOL,
                            content = "ok",
                            kind = CoreChatMessageKind.TOOL_RESULT,
                            turnId = "t1",
                            toolCallId = "call-1",
                            toolName = "WebSearchTool",
                            searchable = false
                        ),
                        CoreChatMessage(role = ChatMessage.ROLE_ASSISTANT, content = "First answer", turnId = "t1")
                    )
                )
            )
        )
        every { repository.streamMessage("Second prompt while saving", any(), any(), any(), any(), any()) } returns flowOf(
            ChatStreamEvent.PassStarted(0),
            ChatStreamEvent.Completed(
                ChatTurnResult(
                    content = "Second answer",
                    toolCalls = emptyList(),
                    intermediateMessages = listOf(
                        CoreChatMessage(role = ChatMessage.ROLE_ASSISTANT, content = "Second answer")
                    )
                )
            )
        )

        val messageInput = control<EditText>(R.id.message_input)
        val sendButton = control<View>(R.id.send_button)
        val inputLayout = control<View>(R.id.input_layout)

        messageInput.setText("First multi-step prompt")
        sendButton.performClick()
        settleMain()

        // Turn 1 finished; background save has not even finished on saveDispatcher yet.
        saveScheduler.runCurrent()
        assertTrue(firstSaveStarted.isCompleted)
        assertEquals(false, viewModel.isLoading.value)
        assertTrue(messageInput.isEnabled)
        assertEquals(1f, inputLayout.alpha, 0.001f)
        assertTrue(control<View>(R.id.btn_add).isEnabled)
        assertTrue(control<View>(R.id.btn_mic).isEnabled)
        assertTrue(sendButton.isEnabled)
        assertEquals(activity.getString(R.string.send), sendButton.contentDescription)

        // Focus, type, and submit follow-up immediately during slow save.
        messageInput.requestFocus()
        messageInput.setText("Second prompt while saving")
        settleMain()
        assertEquals("Second prompt while saving", messageInput.text.toString())

        sendButton.performClick()
        settleMain()
        assertEquals("", messageInput.text.toString())
        assertEquals(true, viewModel.isLoading.value)
        verify(exactly = 0) { repository.streamMessage("Second prompt while saving", any(), any(), any(), any(), any()) }

        // Release Save 1 and verify queued Turn 2 completes and saves in order.
        releaseFirstSave.complete(Unit)
        settleAll()

        assertEquals(false, viewModel.isLoading.value)
        assertTrue(messageInput.isEnabled)
        assertEquals(
            listOf("First multi-step prompt", "First answer", "Second prompt while saving", "Second answer"),
            viewModel.messages.value.orEmpty().map { it.content }
        )
        coVerifyOrder {
            conversationStore.appendMessages("conversation", match { drafts: List<ConversationMessageDraft> ->
                drafts.first().content == "First multi-step prompt" && drafts.last().content == "First answer"
            })
            conversationStore.appendMessages("conversation", match { drafts: List<ConversationMessageDraft> ->
                drafts.first().content == "Second prompt while saving" && drafts.last().content == "Second answer"
            })
        }
    }

    @Test
    fun `background save failure shows snackbar without clearing draft or dropping completed turn`() {
        val releaseSave = CompletableDeferred<Unit>()
        coEvery { conversationStore.appendMessages(any(), any()) } coAnswers {
            releaseSave.await()
            throw IllegalStateException("SD card disconnected")
        }
        every { repository.streamMessage("Initial prompt", any(), any(), any(), any(), any()) } returns flowOf(
            ChatStreamEvent.PassStarted(0),
            ChatStreamEvent.Completed(
                ChatTurnResult(
                    content = "Completed reply",
                    toolCalls = emptyList(),
                    intermediateMessages = listOf(
                        CoreChatMessage(role = ChatMessage.ROLE_ASSISTANT, content = "Completed reply")
                    )
                )
            )
        )

        val messageInput = control<EditText>(R.id.message_input)
        val sendButton = control<View>(R.id.send_button)

        messageInput.setText("Initial prompt")
        sendButton.performClick()
        settleMain()
        saveScheduler.runCurrent()

        // User starts typing a follow-up draft while save is still in flight.
        assertTrue(messageInput.isEnabled)
        messageInput.requestFocus()
        messageInput.setText("Keep my unsent draft")
        settleMain()

        // Background save now fails.
        releaseSave.complete(Unit)
        settleAll()

        // Non-blocking Snackbar surfaced, error consumed, draft and in-memory turn preserved.
        assertNull(viewModel.saveError.value)
        assertNull(viewModel.storageError.value)
        assertEquals("Keep my unsent draft", messageInput.text.toString())
        assertTrue(messageInput.isEnabled)
        val messages = viewModel.messages.value.orEmpty()
        assertEquals(listOf("Initial prompt", "Completed reply"), messages.map { it.content })
        assertFalse(messages.last().isError)

        val expectedSnackbar = activity.getString(R.string.chat_save_failed, "SD card disconnected")
        val snackbarTexts = findAllTextViews(activity.window.decorView).map { it.text.toString() }
        assertTrue("Expected snackbar '$expectedSnackbar' in $snackbarTexts", expectedSnackbar in snackbarTexts)

        // Restore writes and tap the Snackbar Retry action to recover without disturbing the draft.
        var retried = false
        coEvery { conversationStore.appendMessages(any(), any()) } coAnswers {
            retried = true
        }
        val retryAction = activity.window.decorView.findViewById<View>(com.google.android.material.R.id.snackbar_action)
        assertTrue(retryAction != null)
        retryAction.performClick()
        settleAll()

        assertTrue("Expected Retry action to flush the unsaved turn", retried)
        assertNull(viewModel.saveError.value)
        assertEquals("Keep my unsent draft", messageInput.text.toString())
        assertEquals(listOf("Initial prompt", "Completed reply"), viewModel.messages.value.orEmpty().map { it.content })
    }

    private fun findAllTextViews(root: View): List<TextView> {
        val result = mutableListOf<TextView>()
        if (root is TextView) result += root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                result += findAllTextViews(root.getChildAt(i))
            }
        }
        return result
    }

    private fun <T : View> control(id: Int): T = fragment.requireView().findViewById(id)

    private fun settleMain() {
        mainDispatcher.scheduler.advanceUntilIdle()
        shadowOf(Looper.getMainLooper()).idle()
        mainDispatcher.scheduler.advanceUntilIdle()
    }

    private fun settleAll() {
        repeat(4) {
            saveScheduler.advanceUntilIdle()
            mainDispatcher.scheduler.advanceUntilIdle()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
