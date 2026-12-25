package com.clauderemote

import com.clauderemote.session.service.PromptFingerprint
import com.clauderemote.session.service.RefuseReason
import com.clauderemote.session.service.ReplyGuard
import com.clauderemote.util.FileLogger
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Wire model for /reply — kept in sync with wearApp's copy by convention.
 * [prompt] is the WearSessionInfo.prompt the watch showed when the user
 * answered; null (an older watch build) fails closed.
 */
@Serializable
data class WearReplyRequest(val sessionId: String, val text: String, val prompt: String? = null)

/** Wire model for /approve (answer is "y"/"n") — same convention. */
@Serializable
data class WearApproveRequest(val sessionId: String, val answer: String, val prompt: String? = null)

/** Watch -> phone on /jarvis-undo: "Vrátit" of a close Jarvis announced (F4). */
@Serializable
data class WearJarvisUndoRequest(val serverId: String, val tmux: String)

/** Phone -> watch on /jarvis-undo-result: what the undo did, one Czech sentence. */
@Serializable
data class WearJarvisUndoResult(val tmux: String, val text: String)

/** Phone -> watch on /reply-refused: the reply was not sent, and why (shown on the wrist). */
@Serializable
data class WearReplyRefused(val sessionId: String, val message: String)

/**
 * Receives Wearable Data Layer messages from the watch companion app
 * (com.clauderemote.wear): `/reply` (free text from the watch's voice/
 * keyboard input) and `/approve` (y/n). Both route into [OrchestratorHolder]
 * exactly like [ReplyReceiver] does for the notification's RemoteInput
 * action — the same SessionOrchestrator.sendReply, which types nothing unless
 * the session still shows the prompt the watch answered; a refusal goes back
 * on /reply-refused with its reason.
 */
class PhoneWearService : WearableListenerService() {
    override fun onMessageReceived(messageEvent: MessageEvent) {
        when (messageEvent.path) {
            "/ping" -> FileLogger.log(TAG, "Wear ping received")
            "/reply" -> handleReply(messageEvent.data, messageEvent.sourceNodeId)
            "/approve" -> handleApprove(messageEvent.data, messageEvent.sourceNodeId)
            // Lazy history: an OLDER watch build asks for a session's recent
            // messages when it opens a detail screen (the Jarvis-only watch of
            // 2026-11-08 has none; kept so an un-updated watch keeps working). Answered on /history-reply back to the
            // requesting node — a separate channel from /sessions so the
            // routine snapshot push stays small.
            "/history-request" -> handleHistoryRequest(messageEvent.data, messageEvent.sourceNodeId)
            "/jarvis-undo" -> handleJarvisUndo(messageEvent.data, messageEvent.sourceNodeId)
            // The watch as a Jarvis remote (2026-11-08): its Čeká page asks for the proposals and decides them, its
            // Jarvis page asks "Co je nového?". Each runs the Velín's CLI path on Jarvis' server and answers the node.
            "/jarvis-proposals-request" -> handleJarvisProposals(messageEvent.data, messageEvent.sourceNodeId)
            "/jarvis-decide" -> handleJarvisDecide(messageEvent.data, messageEvent.sourceNodeId)
            "/jarvis-news-request" -> handleJarvisNews(messageEvent.sourceNodeId)
            // F5c: "Ano" of Jarvis' question on the wrist
            "/jarvis-yes" -> handleJarvisYes(messageEvent.data, messageEvent.sourceNodeId)
            // Watch-side log line (see wearApp's WearLog) — piggybacks on the
            // phone's existing LogShipper so watch diagnostics show up in the
            // same server-side log file as the phone's, no new infra needed.
            "/log" -> FileLogger.log("Wear", String(messageEvent.data, Charsets.UTF_8))
            else -> FileLogger.log(TAG, "Unhandled wear message: ${messageEvent.path}")
        }
    }

    private fun handleReply(data: ByteArray, sourceNodeId: String) {
        val req = runCatching {
            JSON.decodeFromString<WearReplyRequest>(String(data, Charsets.UTF_8))
        }.getOrNull() ?: return
        val text = req.text.trim()
        if (text.isEmpty()) return
        answer(req.sessionId, req.prompt, ReplyGuard.Reply.TEXT, text, sourceNodeId)
    }

    private fun handleApprove(data: ByteArray, sourceNodeId: String) {
        val req = runCatching {
            JSON.decodeFromString<WearApproveRequest>(String(data, Charsets.UTF_8))
        }.getOrNull() ?: return
        val answer = if (req.answer == "y") "y" else "n"
        answer(req.sessionId, req.prompt, ReplyGuard.Reply.APPROVE, answer, sourceNodeId)
    }

    /**
     * Send what the watch answered through SessionOrchestrator.sendReply: only
     * while the session still shows the prompt the watch showed (checked
     * against the app's state, then against the server's hook event log in
     * the same exec that types the keys). On a refusal nothing is sent and the
     * watch is told why on /reply-refused.
     *
     * Blocks this listener thread for the exec round trip on purpose: the
     * service may be unbound as soon as onMessageReceived returns, and the
     * answer must not be lost half way.
     */
    private fun answer(sessionId: String, rawPrompt: String?, reply: ReplyGuard.Reply, text: String, sourceNodeId: String) {
        val typed = text.takeIf { reply == ReplyGuard.Reply.TEXT }
        val orchestrator = OrchestratorHolder.orchestrator
        if (orchestrator == null) {
            // The process was started only for this message: nothing can be sent, and nothing is queued for later.
            FileLogger.log(TAG, "Wear $reply refused — orchestrator not available")
            tellWatch(sessionId, RefuseReason.APP_NOT_RUNNING, sourceNodeId)
            AlertNotifier.postRefused(this, sessionId, "Claude", RefuseReason.APP_NOT_RUNNING, typed)
            return
        }
        ReplyGuard.watchRefusal(rawPrompt)?.let { why ->
            if (why == RefuseReason.WATCH_OUTDATED) {
                // An old watch build would show "sent" for a reply nobody typed: say it on the phone.
                FileLogger.log(TAG, "Wear $reply for $sessionId refused: watch app outdated (no prompt identity)")
                AlertNotifier.postRefused(this, sessionId, orchestrator.tabTitle(sessionId) ?: "Claude", why, typed)
            } else {
                FileLogger.log(TAG, "Wear $reply for $sessionId refused: unreadable prompt identity")
            }
            tellWatch(sessionId, why, sourceNodeId)
            return
        }
        // An answer from the wrist to a session whose close is still in its undo window (the watch may hold a
        // snapshot from before the close) keeps that session once it reached the pane: sendReply undoes the close
        // after its checks, so a refused answer does not.
        val why = try {
            kotlinx.coroutines.runBlocking {
                orchestrator.sendReply(sessionId, PromptFingerprint.decode(rawPrompt), reply, text)
            }
        } catch (e: Exception) {
            FileLogger.log(TAG, "Wear $reply for $sessionId failed: ${e.message}")
            RefuseReason.NOT_VERIFIABLE
        }
        if (why != null) {
            tellWatch(sessionId, why, sourceNodeId)
            return
        }
        // The wrist answered, so the phone's alert for that session is spent.
        // Without this the bridged copy also stays on the watch, still
        // offering Reply for a question that has already been answered.
        AlertNotifier.clear(this, sessionId)
    }

    /** The reply was not sent: the watch shows [why] (its message) instead of "sent". */
    private fun tellWatch(sessionId: String, why: RefuseReason, sourceNodeId: String) {
        val json = runCatching {
            JSON.encodeToString<WearReplyRefused>(WearReplyRefused(sessionId, why.message))
        }.getOrNull() ?: return
        runCatching {
            Wearable.getMessageClient(this)
                .sendMessage(sourceNodeId, "/reply-refused", json.toByteArray(Charsets.UTF_8))
        }
    }

    /**
     * "Vrátit" from the wrist (Jarvis F4): the phone checks closed.jsonl and restores the session under its own name
     * through the same restore as "Nedávno zavřené" ([com.clauderemote.session.SessionOrchestrator.undoJarvisClose]);
     * anything that needs a choice is left to the app and the sentence says so. The answer goes back on
     * /jarvis-undo-result. Blocks this listener thread for the restore on purpose, like [answer]: the service may be
     * unbound as soon as onMessageReceived returns.
     */
    private fun handleJarvisUndo(data: ByteArray, sourceNodeId: String) {
        val req = runCatching {
            JSON.decodeFromString<WearJarvisUndoRequest>(String(data, Charsets.UTF_8))
        }.getOrNull() ?: return
        if (req.serverId.isBlank() || req.tmux.isBlank()) return
        val orchestrator = OrchestratorHolder.orchestrator
        val text = if (orchestrator == null) {
            "Aplikace na telefonu neběží – vrať to z Nedávno zavřených."
        } else {
            try {
                // the undo has its own limit (JarvisUndo.HEADLESS_TIMEOUT_MS); this one only keeps the listener
                // thread from ever hanging on something outside it (rev-f4-app LOW)
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeoutOrNull(com.clauderemote.session.JarvisUndo.HEADLESS_TIMEOUT_MS + 10_000) {
                        orchestrator.undoJarvisClose(req.serverId, req.tmux)
                    }
                } ?: "Vracení „${com.clauderemote.session.JarvisUndo.alias(req.tmux)}“ neodpovědělo včas. Session se možná spustila: podívej se do seznamu sessions."
            } catch (e: Exception) {
                FileLogger.log(TAG, "Wear Jarvis undo of ${req.tmux} failed: ${e.message}")
                "Vrácení se nepovedlo (${e.javaClass.simpleName}) – zkus to z Nedávno zavřených."
            }
        }
        FileLogger.log(TAG, "Wear Jarvis undo of ${req.tmux} on ${req.serverId}: $text")
        val json = runCatching {
            JSON.encodeToString<WearJarvisUndoResult>(WearJarvisUndoResult(req.tmux, text))
        }.getOrNull() ?: return
        runCatching {
            Wearable.getMessageClient(this)
                .sendMessage(sourceNodeId, "/jarvis-undo-result", json.toByteArray(Charsets.UTF_8))
                .addOnFailureListener { JarvisNotifier.postUndoResult(this, text) }
        }.onFailure { JarvisNotifier.postUndoResult(this, text) }
    }

    /** Sends [json] to the watch on [path]; a failure is only logged (the watch says "Telefon neodpověděl" itself). */
    private fun sendToWatch(sourceNodeId: String, path: String, json: String) {
        runCatching {
            Wearable.getMessageClient(applicationContext).sendMessage(sourceNodeId, path, json.toByteArray(Charsets.UTF_8))
                .addOnFailureListener { e -> FileLogger.log(TAG, "Wear $path not delivered: ${e.message}") }
        }
    }

    /**
     * None of the watch's Jarvis requests runs on this listener thread (review H2): an approved open or restore takes up
     * to 35 s, a proposals read 10 s, the news 15 s, and the listener would hold every other message from the watch back
     * meanwhile, its Ano/Ne included. They run on [JARVIS] (process wide, IO) and answer by message, like
     * /jarvis-undo-result; the same request of one node while its first one runs is dropped, the first answers it. A
     * process killed in between loses the answer: the watch then says "Telefon neodpověděl" after its own timeout.
     */
    private fun handleJarvisProposals(data: ByteArray, sourceNodeId: String) {
        val periodic = com.clauderemote.session.wear.WatchJarvis.proposalsRequest(data).periodic
        val started = JARVIS.submit(
            key = "proposals:$sourceNodeId",
            limitMs = 20_000,
            run = {
                OrchestratorHolder.orchestrator?.jarvisWatchProposals(periodic)
                    ?: com.clauderemote.session.wear.WatchProposals(false, NO_APP)
            },
            onTimeout = { com.clauderemote.session.wear.WatchProposals(false, NO_APP) },
            onError = { e -> com.clauderemote.session.wear.WatchProposals(false, "Návrhy nejdou načíst (${e::class.simpleName})") },
        ) { r ->
            FileLogger.log(TAG, "Wear Jarvis proposals (periodic=$periodic): ok=${r.ok} ${r.items.size}")
            sendToWatch(sourceNodeId, "/jarvis-proposals", JSON.encodeToString(r))
        }
        if (!started) FileLogger.log(TAG, "Wear Jarvis proposals: a read is already running, it answers")
    }

    private fun handleJarvisDecide(data: ByteArray, sourceNodeId: String) {
        val req = runCatching {
            JSON.decodeFromString<com.clauderemote.session.wear.WatchDecideRequest>(String(data, Charsets.UTF_8))
        }.getOrNull() ?: return
        if (req.id.isBlank()) return
        val started = DECIDE.submit(req) { r ->
            FileLogger.log(TAG, "Wear Jarvis decide ${req.id} approve=${req.approve}: ${r.ok} ${r.text}")
            sendToWatch(sourceNodeId, "/jarvis-decide-result", JSON.encodeToString(r))
        }
        if (!started) FileLogger.log(TAG, "Wear Jarvis decide ${req.id}: already running, the first one answers")
    }

    private fun handleJarvisNews(sourceNodeId: String) {
        val started = JARVIS.submit(
            key = "news:$sourceNodeId",
            limitMs = 25_000,
            run = { OrchestratorHolder.orchestrator?.jarvisWatchNews() ?: com.clauderemote.session.wear.WatchNews(false, NO_APP) },
            onTimeout = { com.clauderemote.session.wear.WatchNews(false, NO_APP) },
            onError = { e -> com.clauderemote.session.wear.WatchNews(false, "Novinky nejdou načíst (${e::class.simpleName})") },
        ) { r ->
            FileLogger.log(TAG, "Wear Jarvis news: ok=${r.ok} ${r.text.length} chars")
            sendToWatch(sourceNodeId, "/jarvis-news", JSON.encodeToString(r))
        }
        if (!started) FileLogger.log(TAG, "Wear Jarvis news: already running, it answers")
    }

    /**
     * "Ano" of Jarvis' question from the wrist (F5c): [com.clauderemote.session.SessionOrchestrator.jarvisYes] — only
     * while that question is still the newest thing he said, then the bare "ano" over the checked path into his pane.
     * Off the listener thread like the other Jarvis requests; answered on /jarvis-yes-result (a decision's shape).
     */
    private fun handleJarvisYes(data: ByteArray, sourceNodeId: String) {
        val req = runCatching {
            JSON.decodeFromString<com.clauderemote.session.wear.WatchYesRequest>(String(data, Charsets.UTF_8))
        }.getOrNull() ?: return
        if (req.id.isBlank()) return
        val started = JARVIS.submit(
            key = "yes:${req.id}",
            limitMs = 20_000,
            run = {
                val o = OrchestratorHolder.orchestrator ?: return@submit com.clauderemote.session.wear.WatchDecideResult(req.id, false, NO_APP)
                val (ok, text) = com.clauderemote.voice.conversation.TalkWords.answerOutcome(o.jarvisYes(req.id), "Poslal jsem Jarvisovi „ano“.")
                com.clauderemote.session.wear.WatchDecideResult(req.id, ok, text)
            },
            onTimeout = { com.clauderemote.session.wear.WatchDecideResult(req.id, false, "Nevím, jestli to Jarvisovi odešlo – podívej se k němu.") },
            onError = { e -> com.clauderemote.session.wear.WatchDecideResult(req.id, false, "Neodesláno (${e::class.simpleName}).") },
        ) { r ->
            FileLogger.log(TAG, "Wear Jarvis yes ${req.id}: ok=${r.ok} ${r.text}")
            // the question is answered: the phone's notification of it is spent too
            if (r.ok) JarvisNotifier.cancel(this)
            // the question is marked answered (or refused): the wrist drops its Ano with the next snapshot
            WearSync.pushNow(urgent = false)
            sendToWatch(sourceNodeId, "/jarvis-yes-result", JSON.encodeToString(r))
        }
        if (!started) FileLogger.log(TAG, "Wear Jarvis yes ${req.id}: already running, it answers")
    }

    private fun handleHistoryRequest(data: ByteArray, sourceNodeId: String) {
        val req = runCatching {
            JSON.decodeFromString<WearHistoryRequest>(String(data, Charsets.UTF_8))
        }.getOrNull() ?: return
        val orchestrator = OrchestratorHolder.orchestrator
        if (orchestrator == null) {
            FileLogger.log(TAG, "Wear history request dropped — orchestrator not available")
            return
        }
        // Last ~10 user/assistant messages, each clamped to ~500 chars so the
        // reply stays small over the BT tunnel. Role is "user"/"assistant".
        val messages = orchestrator.recentMessages(req.sessionId, 10).map { (role, text) ->
            WearChatMessage(role, text.take(HISTORY_TEXT_MAX))
        }
        FileLogger.log(TAG, "Wear history for ${req.sessionId}: ${messages.size} msg(s)")
        val json = runCatching {
            JSON.encodeToString<WearHistoryReply>(WearHistoryReply(req.sessionId, messages))
        }.getOrNull() ?: return
        // Fire-and-forget back to the requesting node — never block the service.
        runCatching {
            Wearable.getMessageClient(this)
                .sendMessage(sourceNodeId, "/history-reply", json.toByteArray(Charsets.UTF_8))
        }
    }

    companion object {
        private const val TAG = "PhoneWearService"
        private const val NO_APP = "Telefon neodpověděl (aplikace neběží nebo server mlčí)."

        /** Process-wide, not the service's: the service may be unbound as soon as onMessageReceived returns. */
        private val JARVIS_SCOPE =
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        private val JARVIS = com.clauderemote.session.wear.WatchSingleFlight(JARVIS_SCOPE)
        private val DECIDE = com.clauderemote.session.wear.WatchDecideRelay(JARVIS_SCOPE) { req ->
            OrchestratorHolder.orchestrator?.jarvisWatchDecide(req.id, req.approve, req.textHash)
                ?: com.clauderemote.session.wear.WatchDecideResult(req.id, false, "$NO_APP Stav ověř ve Velínu.")
        }
        private val JSON = Json { ignoreUnknownKeys = true }
        // Per-message clamp — keeps a 10-message reply well within a sane
        // MessageClient payload without truncating mid-conversation context.
        private const val HISTORY_TEXT_MAX = 500
    }
}
