package io.github.wheezyturbo.halflight.update

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.wheezyturbo.halflight.core.UpdateNote
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Finds a newer Halflight on its GitHub releases page, checks it, and hands it to Android to install.
 * Android always asks before anything is installed. Nothing here runs during a take.
 *
 * The check that counts is the signature. A file is only offered to Android when it is signed by the
 * same key as this app, or by one that this app's key handed over to, so a changed download gets nowhere.
 *
 * @param releases address of the releases page, or empty for a build that has no updates
 * @param busy true while a take, a save or the phone check is running
 * @param show opens Android's own install question
 */
class Updater(
    private val context: Context,
    private val releases: String,
    private val busy: () -> Boolean,
    private val show: (Intent) -> Unit,
    private val changed: (State) -> Unit,
) {
    sealed interface State {
        data object Idle : State
        data object Looking : State
        data object Newest : State
        data class Found(val note: UpdateNote) : State
        data class Fetching(val note: UpdateNote, val percent: Int) : State
        /** Fetched and checked. */
        data class Ready(val note: UpdateNote) : State
        data class Asking(val note: UpdateNote) : State
        /** [note] is set when it is worth trying the same version again. */
        data class Failed(val why: String, val note: UpdateNote?) : State
    }

    var state: State = State.Idle
        private set(v) { field = v; if (!closed) changed(v) }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val folder = File(context.cacheDir, "updates")
    private val packages get() = context.packageManager
    private var closed = false

    val available: Boolean get() = releases.isNotEmpty()

    /** Whether to look once a day when the app opens. */
    var byItself: Boolean
        get() = prefs.getBoolean("byItself", true)
        set(v) = prefs.edit().putBoolean("byItself", v).apply()

    private val answers = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = answer(i)
    }

    init {
        if (available) {
            val f = IntentFilter(ANSWER)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(answers, f, Context.RECEIVER_NOT_EXPORTED)
            else @SuppressLint("UnspecifiedRegisterReceiverFlag") context.registerReceiver(answers, f, "${context.packageName}.UPDATES", null)
            io.execute { tidy() }
        }
    }

    private fun tidy() {
        folder.deleteRecursively()
        runCatching { packages.packageInstaller.let { p -> p.mySessions.forEach { s -> p.abandonSession(s.sessionId) } } }
    }

    fun close() {
        if (closed) return
        closed = true
        if (available) runCatching { context.unregisterReceiver(answers) }
        io.shutdownNow()
    }

    private fun run(work: () -> State) {
        io.execute {
            val s = try { work() } catch (e: Exception) {
                Log.w(TAG, "update", e)
                State.Failed(if (e is Refused) e.message!! else if (e is IOException) "Halflight couldn't reach the updates. Check your connection and try again." else "The update didn't work. Try again later.", null)
            }
            main.post { state = s }
        }
    }

    /** Looks quietly if a day has gone by. Says nothing unless there is something new. */
    fun lookNowAndThen(now: Long = System.currentTimeMillis()) {
        if (!available || !byItself || busy() || state != State.Idle) return
        val last = prefs.getLong("looked", 0L)
        if (now - last in 0 until DAY) return
        look(quiet = true)
    }

    fun look(quiet: Boolean = false) {
        if (!available || busy() || state is State.Looking || state is State.Fetching || state is State.Asking) return
        if (!quiet) state = State.Looking
        run {
            try {
                val note = try {
                    UpdateNote.parse(String(open("$releases/latest/download/update.txt").use { it.upTo(UpdateNote.MOST_TEXT + 1) }))
                } catch (e: FileNotFoundException) { null }
                prefs.edit().putLong("looked", System.currentTimeMillis()).apply()
                if (note != null && note.code > ownCode() && note.minSdk <= Build.VERSION.SDK_INT) State.Found(note) else if (quiet) State.Idle else State.Newest
            } catch (e: Exception) {
                // Being offline is no news when nobody asked.
                if (quiet) { Log.i(TAG, "no answer about updates: $e"); State.Idle } else throw e
            }
        }
    }

    fun fetch(note: UpdateNote) {
        if (busy() || state is State.Fetching || state is State.Asking) return
        state = State.Fetching(note, 0)
        run {
            try {
                folder.mkdirs()
                val f = file(note)
                download(note, f)
                verify(note, f)
                State.Ready(note)
            } catch (e: Exception) {
                file(note).delete()
                Log.w(TAG, "fetch", e)
                State.Failed(if (e is Refused) e.message!! else "The download didn't finish. Check your connection and try again.", note)
            }
        }
    }

    private fun file(note: UpdateNote) = File(folder, "${note.code}.apk")

    private fun download(note: UpdateNote, f: File) {
        val sum = MessageDigest.getInstance("SHA-256")
        var got = 0L
        var told = 0
        open("$releases/download/v${note.name}/${note.file}").use { from ->
            f.outputStream().use { to ->
                val b = ByteArray(65536)
                while (true) {
                    val n = from.read(b)
                    if (n < 0) break
                    got += n
                    if (got > note.size) throw Refused("The download is not the file it should be, so Halflight threw it away.")
                    sum.update(b, 0, n)
                    to.write(b, 0, n)
                    val p = (got * 100 / note.size).toInt()
                    if (p >= told + 5) { told = p; main.post { if (state is State.Fetching) state = State.Fetching(note, p) } }
                }
            }
        }
        if (got < note.size) throw IOException("got $got of ${note.size} bytes")
        if (sum.digest().joinToString("") { "%02x".format(it) } != note.sha256) throw Refused("The download is not the file it should be, so Halflight threw it away.")
    }

    @Suppress("DEPRECATION")
    private fun verify(note: UpdateNote, f: File) {
        // Older Androids only read the signature of a file when asked the old way as well.
        val ask = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        val new = packages.getPackageArchiveInfo(f.path, ask) ?: throw Refused("The download isn't a working app, so Halflight threw it away.")
        val own = packages.getPackageInfo(context.packageName, ask)
        if (new.packageName != context.packageName || new.longVersionCode != note.code || new.longVersionCode <= own.longVersionCode)
            throw Refused("The download isn't the Halflight it says it is, so Halflight threw it away.")
        val mine = own.signingInfo?.apkContentsSigners?.singleOrNull()
        // The history runs from the first key to the newest, when a key was handed over properly.
        val theirs = signers(new)
        if (mine == null || theirs.none { it == mine }) throw Refused("The download isn't signed by Halflight, so Halflight threw it away.")
    }

    private fun signers(p: PackageInfo): List<android.content.pm.Signature> {
        val s = p.signingInfo ?: return emptyList()
        return if (s.hasMultipleSigners()) emptyList() else s.signingCertificateHistory?.toList().orEmpty()
    }

    /** Hands the checked file to Android, which shows its own question. */
    fun install(note: UpdateNote) {
        if (state !is State.Ready || busy()) return
        state = State.Asking(note)
        run {
            val f = file(note)
            // Checked again right before use, in case it has been sitting there.
            verify(note, f)
            val p = packages.packageInstaller
            val id = p.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(f.length())
            })
            p.openSession(id).use { s ->
                s.openWrite("halflight", 0, f.length()).use { to -> f.inputStream().use { it.copyTo(to) }; s.fsync(to) }
                // Android fills in its answer, so this one intent has to stay changeable. It can only reach this app.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                s.commit(PendingIntent.getBroadcast(context, id, Intent(ANSWER).setPackage(context.packageName), flags).intentSender)
            }
            State.Asking(note)
        }
    }

    /** For when Android's question was left without an answer. */
    fun askAgain() {
        val note = (state as? State.Asking)?.note ?: return
        state = State.Ready(note)
        io.execute { runCatching { packages.packageInstaller.let { p -> p.mySessions.forEach { s -> p.abandonSession(s.sessionId) } } } }
        install(note)
    }

    private fun answer(i: Intent) {
        val note = (state as? State.Asking)?.note ?: return
        when (val s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // A take may have started in the meantime, and the question would end it.
                if (busy()) {
                    runCatching { packages.packageInstaller.abandonSession(i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)) }
                    state = State.Ready(note)
                    return
                }
                @Suppress("DEPRECATION") val ask: Intent? = i.getParcelableExtra(Intent.EXTRA_INTENT)
                if (ask == null) state = State.Failed("Android didn't open its install screen.", note) else show(ask)
            }
            PackageInstaller.STATUS_SUCCESS -> state = State.Newest
            PackageInstaller.STATUS_FAILURE_ABORTED -> state = State.Ready(note)
            else -> {
                Log.w(TAG, "install answered $s: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                state = State.Failed(when (s) {
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "There isn't enough space to install the update."
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "Android or a security app blocked the install."
                    else -> "Android turned the update down."
                }, note)
            }
        }
    }

    private fun ownCode() = packages.getPackageInfo(context.packageName, 0).longVersionCode

    private class Refused(why: String) : Exception(why)

    companion object {
        private const val TAG = "HalflightUpdate"
        private const val ANSWER = "io.github.wheezyturbo.halflight.UPDATE_ANSWER"
        private const val DAY = 24 * 60 * 60 * 1000L

        /** Opens an address. Tests put local files here. */
        var open: (String) -> InputStream = ::web

        private fun web(address: String): InputStream {
            val c = URI(address).toURL().openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            // The usual name gives away the phone's model, and GitHub has no need of it.
            c.setRequestProperty("User-Agent", "Halflight")
            try {
                val code = c.responseCode
                // GitHub sends downloads on to its own file servers, and nowhere else is right.
                val h = c.url.host
                if (c.url.protocol != "https" || !(h == "github.com" || h.endsWith(".githubusercontent.com"))) throw IOException("sent on to $h")
                if (code == 404) throw FileNotFoundException(address)
                if (code != 200) throw IOException("answer $code")
                return c.inputStream
            } catch (e: IOException) { c.disconnect(); throw e }
        }

        private fun InputStream.upTo(most: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val b = ByteArray(4096)
            while (out.size() < most) { val n = read(b, 0, minOf(b.size, most - out.size())); if (n < 0) break; out.write(b, 0, n) }
            return out.toByteArray()
        }
    }
}
