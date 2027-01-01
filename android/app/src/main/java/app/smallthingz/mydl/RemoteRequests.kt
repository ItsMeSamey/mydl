package app.smallthingz.mydl

import java.net.URI
import java.util.UUID

internal data class Request(val sender: String, val id: String, val url: String)

internal interface Mailbox {
    fun read(key: String): ByteArray?
    fun write(key: String, bytes: ByteArray)
}

internal class RemoteRequests(private val box: Mailbox, private val local: String, roster: List<String>) {
    val peers = roster.filter { it != local }

    init {
        require(local in roster && roster.all { it.matches(Regex("[0-9a-f]{64}")) })
    }

    companion object {
        fun valid(url: String): Boolean {
            if (url.length !in 1..4096 || url.toByteArray().size > 4096 ||
                url.any { it.isISOControl() || it.category == CharCategory.FORMAT }) return false
            val uri = try { URI(url) } catch (_: java.net.URISyntaxException) { return false }
            return uri.scheme in listOf("http", "https") && !uri.host.isNullOrEmpty() &&
                uri.rawUserInfo == null && uri.port <= 65535
        }
    }

    private fun pending(from: String, to: String): Request? {
        val bytes = box.read("req.$from.$to") ?: return null
        require(bytes.size in 34..4129)
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        val id = text.take(32)
        val url = text.drop(33)
        require(text[32] == '\n' && id.matches(Regex("[0-9a-f]{32}")) && valid(url))
        if (id.toByteArray().contentEquals(box.read("ack.$to.$from"))) return null
        return Request(from, id, url)
    }

    fun send(target: String, url: String): Boolean {
        require(target in peers && valid(url))
        if (pending(local, target) != null) return false
        val id = UUID.randomUUID().toString().replace("-", "")
        box.write("req.$local.$target", "$id\n$url".toByteArray())
        return true
    }

    fun next(decided: (Request) -> Boolean): Request? {
        for (peer in peers) {
            val request = try { pending(peer, local) ?: continue }
                catch (_: IllegalArgumentException) { continue }
                catch (_: java.nio.charset.CharacterCodingException) { continue }
            if (!decided(request)) return request
            acknowledge(request)
        }
        return null
    }

    fun decide(request: Request, save: () -> Boolean) {
        require(request.sender in peers && pending(request.sender, local) == request)
        check(save())
        acknowledge(request)
    }

    private fun acknowledge(request: Request) =
        box.write("ack.$local.${request.sender}", request.id.toByteArray())
}
