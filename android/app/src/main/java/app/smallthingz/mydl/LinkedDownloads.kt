package app.smallthingz.mydl

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import com.smallthingz.mysync.client.Call
import com.smallthingz.mysync.client.Identity
import com.smallthingz.mysync.client.MySyncClient
import com.smallthingz.mysync.client.ProviderTrust
import com.smallthingz.mysync.client.Result
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.function.Consumer

private const val RESOURCE = "mydl-requests-v1"
private val trust = ProviderTrust("app.itsmesamey.mysync",
    "3866bc43d3dd58bc0cfa9c716a93aaa6f34abdfaa7315a3b924079397d1decfe")
private val worker = Executors.newSingleThreadExecutor()

private fun <T> Call<T>.await(): T = (completion.toCompletableFuture().get() as Result.Ok).value

private class SyncBox(val client: MySyncClient) : Mailbox {
    override fun read(key: String): ByteArray? =
        when (val result = client.get(RESOURCE, key).completion.toCompletableFuture().get()) {
            is Result.Ok -> result.value
            Result.Absent -> null
            else -> error("MySync read failed")
        }

    override fun write(key: String, bytes: ByteArray) {
        client.put(RESOURCE, key, bytes).await()
    }
}

internal class LinkedDownloads(private val host: Activity, private val store: SharedPreferences,
                               private val start: Consumer<String>) {
    private var dialog: AlertDialog? = null
    @Volatile private var resumed = false
    private var busy = false
    val button = Button(host).apply {
        text = "Linked downloads"
        setOnClickListener {
            show(AlertDialog.Builder(host).setTitle("Linked downloads")
                .setItems(arrayOf("Send a link", "Check for requests")) { _, index ->
                    if (index == 0) compose() else refresh(true)
                })
        }
    }

    fun resume() {
        resumed = true
        if (dialog?.isShowing != true) refresh(false)
    }

    fun pause() { resumed = false }
    fun close() { dialog?.dismiss() }

    private fun show(builder: AlertDialog.Builder) {
        dialog = builder.show()
    }

    private fun message(text: String) = Toast.makeText(host, text, Toast.LENGTH_LONG).show()

    private fun pass(expected: Identity? = null, manual: Boolean = true,
                     work: (Identity, RemoteRequests) -> (() -> Unit)) {
        if (busy) return
        busy = true
        button.isEnabled = false
        worker.execute {
            val finish: () -> Unit = try {
                check(resumed && MySyncClient.available(host, trust))
                val owner = MySyncClient.inspect(host, trust).await()
                check(expected == null || owner == expected)
                val client = MySyncClient(host, owner, trust)
                client.register(RESOURCE, "MyDL").await()
                val requests = RemoteRequests(SyncBox(client), owner.local, client.roster().await())
                check(resumed)
                work(owner, requests)
            } catch (_: Exception) {
                { if (manual) message("Check MySync and linked devices, then retry.") }
            }
            host.runOnUiThread {
                button.isEnabled = true
                busy = false
                if (resumed && !host.isFinishing && !host.isDestroyed) finish()
            }
        }
    }

    private fun compose() {
        val input = EditText(host).apply {
            hint = "https://"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        show(AlertDialog.Builder(host).setTitle("Send download link").setView(input)
            .setNegativeButton("Cancel", null).setPositiveButton("Choose device") { _, _ ->
                val url = input.text.toString().trim()
                if (!RemoteRequests.valid(url)) message("Enter an HTTP or HTTPS link without login details.")
                else pass { owner, requests -> { choose(owner, requests.peers, url) } }
            })
    }

    private fun choose(owner: Identity, peers: List<String>, url: String) {
        if (peers.isEmpty()) return message("No other linked devices")
        show(AlertDialog.Builder(host).setTitle("Send download to")
            .setItems(peers.toTypedArray()) { _, index ->
                pass(owner) { _, requests ->
                    val sent = requests.send(peers[index], url)
                    return@pass { message(if (sent) "Queued in MySync" else "Previous request still pending") }
                }
            }.setNegativeButton("Cancel", null))
    }

    private fun receipt(owner: Identity, r: Request) =
        "remote.${owner.account}.${owner.local}.${r.sender}.${r.id}"

    private fun digest(r: Request) = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(r.url.toByteArray()))

    private fun refresh(manual: Boolean) = pass(manual = manual) { owner, requests ->
        val incoming = requests.next { r ->
            check(resumed)
            // A failed commit can still be visible in memory. Flush it before replaying an ack.
            val saved = store.getString(receipt(owner, r), null)
            if (saved == null) false else {
                check(saved == digest(r))
                check(store.edit().putLong("remoteFlush", System.nanoTime()).commit())
                true
            }
        }
        return@pass {
            if (incoming != null) confirm(owner, incoming)
            else if (manual) message("No pending requests")
        }
    }

    private fun confirm(owner: Identity, request: Request) {
        show(AlertDialog.Builder(host).setTitle("Download on this device?")
            .setMessage("${request.url}\n\nLinked device ID\n${request.sender}")
            .setNeutralButton("Later", null)
            .setNegativeButton("Decline") { _, _ -> decide(owner, request, false) }
            .setPositiveButton("Download") { _, _ -> decide(owner, request, true) })
    }

    private fun decide(owner: Identity, request: Request, accept: Boolean) = pass(owner) { _, requests ->
        requests.decide(request) {
            check(resumed)
            val key = receipt(owner, request)
            check(!store.contains(key))
            val edit = store.edit().putString(key, digest(request))
            if (accept) {
                val existing = store.all.entries.find { it.key.startsWith("job") && it.value == request.url }
                var stamp = System.currentTimeMillis() * 1000
                while (store.contains("job$stamp")) stamp++
                val id = existing?.key ?: "job$stamp"
                if (existing == null) {
                    val lanes = host.getSharedPreferences("settings", 0).getInt("connections", 4)
                    edit.putString(id, request.url).putInt("lanes$id", lanes)
                }
                check(edit.commit())
                host.runOnUiThread {
                    if (resumed && store.getString(id, null) == request.url &&
                        store.getString("state$id", null) != "Complete") start.accept(id)
                }
            } else check(edit.commit())
            true
        }
        return@pass { refresh(false) }
    }
}
