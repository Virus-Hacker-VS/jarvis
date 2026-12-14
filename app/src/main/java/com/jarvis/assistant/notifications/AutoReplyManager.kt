package com.jarvis.assistant.notifications

import android.app.KeyguardManager
import android.app.Notification
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.service.notification.StatusBarNotification
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.network.GeminiTextClient
import com.jarvis.assistant.network.ReplyContextTurn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Reads incoming WhatsApp / Messenger / Instagram notifications (including multi-message
 * MessagingStyle bundles and per-thread history), prepares a real natural reply with Gemini,
 * and sends it through the notification's RemoteInput or accessibility fallback.
 */
object AutoReplyManager {
    private const val TAG = "AutoReplyManager"
    private const val HANDLED_TTL_MS = 10 * 60 * 1000L
    private const val THREAD_HISTORY_TTL_MS = 6 * 60 * 60 * 1000L
    private const val MAX_THREAD_TURNS = 8

    private data class Incoming(
        val appName: String,
        val sender: String,
        val body: String,
        val threadKey: String,
        val isGroup: Boolean,
        val groupName: String,
        val bundledPriorTurns: List<ReplyContextTurn>,
        val notification: Notification,
        val notificationKey: String
    )

    private data class RecentEntry(val seenAt: Long, val textHash: Int)
    private data class StoredTurn(val turn: ReplyContextTurn, val timestampMs: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val generateLock = Mutex()

    private val handled = object : LinkedHashMap<String, RecentEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RecentEntry>?): Boolean {
            return size > 300
        }
    }
    private val threadHistory = object : LinkedHashMap<String, MutableList<StoredTurn>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableList<StoredTurn>>?): Boolean {
            return size > 100
        }
    }
    private val lastSentReplyText = mutableMapOf<String, Pair<String, Long>>()
    private val processing = mutableSetOf<String>()
    private val lastReplyAt = mutableMapOf<String, Long>()

    private val supportedApps = mapOf(
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "com.facebook.orca" to "Messenger",
        "com.instagram.android" to "Instagram"
    )

    private fun appKeyFor(packageName: String): String? = when {
        packageName.startsWith("com.whatsapp") -> "whatsapp"
        packageName == "com.facebook.orca" -> "messenger"
        packageName == "com.instagram.android" -> "instagram"
        else -> null
    }

    fun onNotification(context: Context, sbn: StatusBarNotification) {
        val appName = supportedApps[sbn.packageName] ?: return
        val preferences = try {
            JarvisApp.instance.preferences
        } catch (_: Throwable) {
            return
        }
        if (!preferences.isAutoReplyEnabled) return
        val selectedKey = appKeyFor(sbn.packageName) ?: return
        if (selectedKey !in preferences.autoReplyApps) return

        // If the owner is already using that messaging app, let them answer normally.
        val activePackage = JarvisAccessibilityService.instance
            ?.getActiveRootNode()?.packageName?.toString()
        if (activePackage == sbn.packageName) return

        val incoming = parse(sbn, appName) ?: return

        // Guard against replying to notifications triggered by our own just-sent reply
        synchronized(lastSentReplyText) {
            val recentSelf = lastSentReplyText[incoming.threadKey]
            if (recentSelf != null &&
                System.currentTimeMillis() - recentSelf.second < 60_000L &&
                incoming.body.trim().equals(recentSelf.first.trim(), ignoreCase = true)
            ) {
                return
            }
        }

        val key = "${sbn.packageName}|${incoming.notificationKey}|${incoming.body.hashCode()}"

        synchronized(handled) {
            val previous = handled[key]
            val now = System.currentTimeMillis()
            if (previous != null && now - previous.seenAt < HANDLED_TTL_MS) return
            handled[key] = RecentEntry(now, incoming.body.hashCode())
        }
        synchronized(processing) {
            if (!processing.add(key)) return
        }

        scope.launch {
            try {
                // Tiny settle delay lets the messaging app attach RemoteInput actions cleanly.
                delay(150L)

                val contextTurns = buildCombinedHistory(incoming)

                val reply = generateLock.withLock {
                    GeminiTextClient.generateReply(
                        context = context,
                        appName = incoming.appName,
                        sender = incoming.sender,
                        message = incoming.body,
                        recentTurns = contextTurns,
                        isGroup = incoming.isGroup,
                        groupName = incoming.groupName
                    )
                }?.trim()?.takeIf { it.isNotBlank() }

                if (reply == null) {
                    Log.w(TAG, "Auto-reply skipped for ${incoming.sender}: real AI reply unavailable")
                    synchronized(handled) { handled.remove(key) }
                    return@launch
                }

                val sent = sendDirectReply(context, incoming, reply) ||
                    openAppForAccessibilityReply(context, sbn, reply)
                if (sent) {
                    val sentAt = System.currentTimeMillis()
                    synchronized(lastReplyAt) {
                        lastReplyAt[incoming.threadKey] = sentAt
                    }
                    synchronized(lastSentReplyText) {
                        lastSentReplyText[incoming.threadKey] = reply to sentAt
                    }
                    recordExchange(incoming, reply, sentAt)
                    Log.i(TAG, "Natural AI auto-reply sent to ${incoming.sender} on ${incoming.appName}")
                } else {
                    Log.w(TAG, "No usable reply action for ${sbn.packageName}; message left untouched")
                    synchronized(handled) { handled.remove(key) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Auto-reply failed: ${t.message}")
                synchronized(handled) { handled.remove(key) }
            } finally {
                synchronized(processing) { processing.remove(key) }
            }
        }
    }

    private fun parse(sbn: StatusBarNotification, appName: String): Incoming? {
        val notification = sbn.notification ?: return null
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) return null
        if (notification.category == Notification.CATEGORY_CALL ||
            notification.category == Notification.CATEGORY_MISSED_CALL ||
            notification.category == Notification.CATEGORY_SERVICE
        ) return null

        val extras = notification.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?.toString()?.trim().orEmpty()
        val isGroup = conversationTitle.isNotBlank()

        // Prefer structured MessagingStyle messages so bundled unread texts are read in full
        val messagingTurns = extractMessagingBundleTurns(extras, defaultSender = title)
        val rawText = (
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            )?.toString()?.trim().orEmpty()

        var sender = title
        var body = rawText
        val bundledPriorTurns = mutableListOf<ReplyContextTurn>()

        if (messagingTurns.isNotEmpty()) {
            val latest = messagingTurns.last()
            sender = latest.sender.ifBlank { title }
            body = latest.text
            if (messagingTurns.size > 1) {
                bundledPriorTurns.addAll(messagingTurns.dropLast(1).takeLast(4))
            }
        } else {
            val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            if (isGenericText(rawText) && textLines != null && textLines.isNotEmpty()) {
                val parsedLines = textLines.mapNotNull { line ->
                    splitSenderPrefix(line.toString().trim(), fallbackSender = title)
                }
                if (parsedLines.isNotEmpty()) {
                    val latest = parsedLines.last()
                    sender = latest.sender
                    body = latest.text
                    if (parsedLines.size > 1) {
                        bundledPriorTurns.addAll(parsedLines.dropLast(1).takeLast(4))
                    }
                }
            }
        }

        if (isGroup && messagingTurns.isEmpty()) {
            val split = splitSenderPrefix(body, fallbackSender = sender)
            if (split != null) {
                sender = split.sender
                body = split.text
            }
        }

        if (sender.isBlank() || body.isBlank() || body.length > 600) return null
        if (isGenericText(body) || looksSensitive(body)) return null

        // If Android attached RemoteInput history showing we just replied and the latest
        // message matches our own reply history, avoid re-answering our own text.
        val remoteHistory = extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)
        if (remoteHistory != null && remoteHistory.isNotEmpty()) {
            val latestReply = remoteHistory.firstOrNull()?.toString()?.trim().orEmpty()
            if (latestReply.isNotBlank() && body.equals(latestReply, ignoreCase = true)) {
                return null
            }
        }

        val threadKey = "${sbn.packageName}|${conversationTitle.ifBlank { title }}"
        val notificationKey = sbn.key ?: "${sbn.id}"
        return Incoming(
            appName = appName,
            sender = sender,
            body = body,
            threadKey = threadKey,
            isGroup = isGroup,
            groupName = conversationTitle,
            bundledPriorTurns = bundledPriorTurns,
            notification = notification,
            notificationKey = notificationKey
        )
    }

    @Suppress("DEPRECATION")
    private fun extractMessagingBundleTurns(
        extras: Bundle,
        defaultSender: String
    ): List<ReplyContextTurn> {
        val rawMessages = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return emptyList()
        val turns = mutableListOf<ReplyContextTurn>()
        for (item in rawMessages) {
            val bundle = item as? Bundle ?: continue
            val msgText = bundle.getCharSequence("text")?.toString()?.trim().orEmpty()
            if (msgText.isBlank()) continue
            var msgSender = ""
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val person = bundle.getParcelable("sender_person") as? Person
                msgSender = person?.name?.toString()?.trim().orEmpty()
            }
            if (msgSender.isBlank()) {
                msgSender = bundle.getCharSequence("sender")?.toString()?.trim().orEmpty()
            }
            val cleanSender = msgSender.ifBlank { defaultSender }
            if (cleanSender.isNotBlank() && !isGenericText(msgText)) {
                turns.add(ReplyContextTurn(sender = cleanSender, text = msgText, isFromOwner = false))
            }
        }
        return turns
    }

    private fun splitSenderPrefix(text: String, fallbackSender: String): ReplyContextTurn? {
        if (text.isBlank()) return null
        val separator = text.indexOf(": ")
        if (separator in 1..40) {
            val possibleSender = text.substring(0, separator).trim()
            val possibleBody = text.substring(separator + 2).trim()
            if (possibleSender.isNotBlank() && possibleBody.isNotBlank()) {
                return ReplyContextTurn(sender = possibleSender, text = possibleBody, isFromOwner = false)
            }
        }
        return ReplyContextTurn(sender = fallbackSender, text = text, isFromOwner = false)
    }

    private fun buildCombinedHistory(incoming: Incoming): List<ReplyContextTurn> {
        val now = System.currentTimeMillis()
        val stored = synchronized(threadHistory) {
            val list = threadHistory[incoming.threadKey]
            list?.removeAll { now - it.timestampMs > THREAD_HISTORY_TTL_MS }
            list?.map { it.turn }.orEmpty()
        }
        if (incoming.bundledPriorTurns.isEmpty()) return stored

        val merged = stored.toMutableList()
        for (bundled in incoming.bundledPriorTurns) {
            val alreadyTracked = merged.any {
                !it.isFromOwner &&
                    it.sender.equals(bundled.sender, ignoreCase = true) &&
                    it.text == bundled.text
            }
            if (!alreadyTracked) merged.add(bundled)
        }
        return merged.takeLast(MAX_THREAD_TURNS)
    }

    private fun recordExchange(incoming: Incoming, reply: String, timestampMs: Long) {
        synchronized(threadHistory) {
            val list = threadHistory.getOrPut(incoming.threadKey) { mutableListOf() }
            list.add(StoredTurn(ReplyContextTurn(incoming.sender, incoming.body, isFromOwner = false), timestampMs))
            list.add(StoredTurn(ReplyContextTurn("Me", reply, isFromOwner = true), timestampMs))
            while (list.size > MAX_THREAD_TURNS) {
                list.removeAt(0)
            }
        }
    }

    internal fun isGenericText(text: String): Boolean {
        val clean = text.lowercase().trim()
        if (clean.matches(Regex("^\\d+ new messages?$"))) return true
        return clean in setOf(
            "new message", "sent you a message", "sent a message", "message",
            "photo", "video", "voice message", "audio message", "missed call",
            "missed voice call", "tap to view", "attachment", "sticker", "gif",
            "document", "contact card", "location", "you have a new message"
        )
    }

    internal fun looksSensitive(text: String): Boolean {
        val lower = text.lowercase()
        if (Regex("\\b(otp|one[- ]time password|verification code|passcode)\\b").containsMatchIn(lower)) {
            return true
        }
        if (Regex("\\b\\d{4,8}\\b").containsMatchIn(text) &&
            Regex("\\b(code|pin|password|otp|verify|verification)\\b").containsMatchIn(lower)
        ) {
            return true
        }
        return false
    }

    private fun sendDirectReply(context: Context, incoming: Incoming, reply: String): Boolean {
        val action = findReplyAction(incoming.notification) ?: return false
        val remoteInput = action.remoteInputs
            ?.firstOrNull { it.allowFreeFormInput }
            ?: action.remoteInputs?.firstOrNull()
            ?: return false

        return try {
            val intent = Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val results = Bundle().apply {
                putCharSequence(remoteInput.resultKey, reply)
            }
            RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, results)
            action.actionIntent.send(context, 0, intent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Direct reply action failed: ${t.message}")
            false
        }
    }

    private fun findReplyAction(notification: Notification): Notification.Action? {
        val actions = notification.actions ?: return null
        return actions.firstOrNull { action ->
            action.remoteInputs?.any { it.allowFreeFormInput } == true &&
                action.title?.toString()?.contains("reply", ignoreCase = true) == true
        } ?: actions.firstOrNull { action ->
            action.remoteInputs?.any { it.allowFreeFormInput } == true
        } ?: actions.firstOrNull { it.remoteInputs?.isNotEmpty() == true }
    }

    /**
     * Fallback for apps/builds without RemoteInput: opens the conversation when the device
     * is unlocked and hands typing + Send tap to JarvisAccessibilityService.
     */
    private fun openAppForAccessibilityReply(
        context: Context,
        sbn: StatusBarNotification,
        reply: String
    ): Boolean {
        if (!supportedApps.containsKey(sbn.packageName)) return false
        val service = JarvisAccessibilityService.instance ?: return false
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        if (!power.isInteractive) return false
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true) return false

        val contentIntent = sbn.notification.contentIntent ?: return false
        service.armAutoReply(reply, sbn.packageName)
        return try {
            contentIntent.send(
                context,
                0,
                Intent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Accessibility reply fallback could not open the conversation: ${t.message}")
            service.cancelAutoReply()
            false
        }
    }
}
