package com.backrecorderapp.data.cloud

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

/**
 * An in-process stand-in for the slice of the Drive v3 REST API this app uses.
 *
 * It exists so the **real** Drive client can be exercised: the test swaps the endpoint, not the
 * implementation, so request shapes, the resumable-upload protocol and the reflective JSON
 * parsing all run for real against recorded, assertable state.
 *
 * What it models, and why each piece is here:
 * - `files.list` with Drive's `q` language, because [DriveCloudStorage] resolves folders by query
 *   and a wrong parent clause is exactly the bug class this fake is for;
 * - `files.create`, both the resumable upload protocol the Drive client uses for media and the
 *   plain metadata POST used for folders;
 * - `files.get` / `files.update` with `addParents` / `removeParents`, which is how a recovery move
 *   happens, so the resulting parentage can be asserted;
 * - `files.delete`, so buffer cleanup can be observed — and so a recovery folder misplaced inside
 *   `staging` would actually be destroyed here, rather than merely looking wrong;
 * - `about.get`, which is how [DriveAboutIdentityResolver] decides whose Drive a token writes to.
 *
 * Tokens are checked on every request. [revokeToken] makes the server answer 401 to a token it
 * previously accepted, which is how the force-refresh path is driven. [switchAccount] models
 * connecting a *different* Google account: a fresh, empty Drive whose file ids the previous
 * account's cached ids can never match.
 *
 * Bound to the loopback interface only, on an ephemeral port.
 */
@Singleton
class FakeDriveServer @Inject constructor() {

    /**
     * A file or folder in the fake Drive.
     *
     * Every mutable field is safe to read from another thread: a recovery move PATCHes `parents`
     * on a connection thread while the test polls the same entry and the sync loop lists it.
     * `parents` is copy-on-write so an iteration cannot see it change underneath.
     */
    class Entry(
        val id: String,
        name: String,
        val mimeType: String,
        parents: List<String>,
        val createdTime: Long,
        content: ByteArray? = null,
        trashed: Boolean = false,
        /** The app-private metadata a saved-recording upload stamps its run id into (#92). */
        val appProperties: Map<String, String> = emptyMap()
    ) {
        @Volatile
        var name: String = name

        @Volatile
        var content: ByteArray? = content

        @Volatile
        var trashed: Boolean = trashed

        val parents: MutableList<String> = CopyOnWriteArrayList(parents)
    }

    /** One request as the server saw it, for assertions about retries and bearer tokens. */
    data class Call(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val bearerToken: String?,
        val status: Int
    )

    private var serverSocket: ServerSocket? = null
    private var workers = Executors.newCachedThreadPool()
    private val ids = AtomicInteger(0)

    /**
     * Sockets currently being served. [stop] closes them: shutting the pool down cannot interrupt
     * a thread blocked reading one, and a handler that outlives the test would write entries into
     * the *next* test's freshly reset map.
     */
    private val openSockets = Collections.synchronizedSet(mutableSetOf<Socket>())

    private val entries = Collections.synchronizedMap(LinkedHashMap<String, Entry>())
    private val calls = Collections.synchronizedList(mutableListOf<Call>())
    private val revoked = Collections.synchronizedSet(mutableSetOf<String>())

    /** Open resumable upload sessions: upload id to the metadata the initiation carried. */
    private val uploadSessions = Collections.synchronizedMap(mutableMapOf<String, JSONObject>())

    @Volatile
    private var failNextUploadResponse: Boolean = false

    @Volatile
    private var beforeRefusingNextUpload: (() -> Unit)? = null

    @Volatile
    private var storageFull: Boolean = false

    private val unansweredReachabilityChecks = AtomicInteger(0)

    @Volatile
    private var maxPageSize: Int = DEFAULT_MAX_PAGE_SIZE

    @Volatile
    private var accountId: String = DEFAULT_ACCOUNT_ID

    @Volatile
    private var accountEmail: String = DEFAULT_ACCOUNT_EMAIL

    @Volatile
    private var port: Int = 0

    /** Where the Drive client should point. Only valid once [start] has returned. */
    val rootUrl: String get() = "http://127.0.0.1:$port/"

    fun start() {
        if (serverSocket != null) return
        workers = Executors.newCachedThreadPool()
        val socket = ServerSocket(0, BACKLOG, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        thread(name = "FakeDriveServer", isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: Exception) {
                    // Only a closed listener means "stop"; anything else is transient and must
                    // not silently kill the server for the rest of the test.
                    if (socket.isClosed) return@thread
                    android.util.Log.w("FakeDriveServer", "accept() failed", e)
                    continue
                }
                // Registered here, not inside serve(): between accept() and the pool picking the
                // task up, a request is already in flight, and a task rejected by a concurrent
                // shutdown would otherwise leave the socket untracked and never closed.
                register(client)
                try {
                    workers.execute { serve(client) }
                } catch (e: Throwable) {
                    // stop() can shut the pool down between accept() and dispatch, and an
                    // uncaught throw on this thread would kill the test process rather than fail
                    // a test.
                    unregister(client)
                    runCatching { client.close() }
                    return@thread
                }
            }
        }
    }

    /**
     * Stops accepting, hangs up on anything in flight and waits for the handlers to finish.
     *
     * The waiting matters: this server is a process-wide `@Singleton`, so a handler still running
     * when the next test calls [reset] would add a second `BackRecorder` folder to the fresh map
     * and make that test fail somewhere unrelated.
     */
    fun stop() {
        serverSocket?.close()
        serverSocket = null
        workers.shutdownNow()

        // Closing is repeated rather than done once from a snapshot: a connection accepted just
        // before the listener closed can still be registering while the first sweep runs. A
        // closed socket makes a blocked read throw at once, so this normally drains immediately.
        val deadline = System.currentTimeMillis() + SHUTDOWN_TIMEOUT_MS
        var drained = false
        while (!drained && System.currentTimeMillis() < deadline) {
            synchronized(openSockets) { openSockets.toList() }
                .forEach { runCatching { it.close() } }
            drained = runCatching {
                workers.awaitTermination(DRAIN_POLL_MS, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
        }
        if (!drained) {
            // Loud on purpose: a surviving handler writes into the *next* test's freshly reset
            // state, which would surface as an unexplained failure somewhere else entirely.
            android.util.Log.e(
                "FakeDriveServer",
                "Handlers still running after stop(); " + openSockets.size + " socket(s) open"
            )
        }
    }

    /** Forgets every file, call and revocation, keeping the current account. */
    fun reset() {
        entries.clear()
        calls.clear()
        revoked.clear()
        uploadSessions.clear()
        failNextUploadResponse = false
        beforeRefusingNextUpload = null
        storageFull = false
        unansweredReachabilityChecks.set(0)
        maxPageSize = DEFAULT_MAX_PAGE_SIZE
        accountId = DEFAULT_ACCOUNT_ID
        accountEmail = DEFAULT_ACCOUNT_EMAIL
    }

    /**
     * Models connecting a different Google account: a Drive of its own, with none of the previous
     * account's files in it. Anything that reused a folder id across the switch would be writing
     * to an id this Drive has never heard of.
     */
    fun switchAccount(accountId: String, email: String) {
        entries.clear()
        uploadSessions.clear()
        this.accountId = accountId
        this.accountEmail = email
    }

    /**
     * Models the failure behind #92: Drive accepts and stores the bytes, then the client never
     * sees the response. The entry is created exactly as a successful upload would create it and
     * the uploader is told the attempt failed, so its retry runs against a Drive that already
     * holds the file.
     *
     * One-shot, so the attempt after it can succeed.
     */
    fun failAfterNextUpload() {
        failNextUploadResponse = true
    }

    /**
     * The ordinary transport failure: the bytes never reach Drive, so the retry has nothing of
     * its own to find. It is what tells a probe that asks "is there a file like this?" apart from
     * one that asks "is there the file *I* uploaded?" - only the former matches here, wrongly.
     *
     * One-shot, so the attempt after it can succeed. [beforeAnswering] runs while the client is
     * still waiting for the failure, so what it changes is in place before the client can react.
     */
    fun failNextUploadBeforeStoring(beforeAnswering: () -> Unit = {}) {
        beforeRefusingNextUpload = beforeAnswering
    }

    /**
     * Refuses every upload until [reset], as Drive does once the account is out of space. The app
     * reads this 403 as final, so it reports the failure without retrying first.
     */
    fun refuseUploadsForFullStorage() {
        storageFull = true
    }

    /**
     * Holds the next reachability check's connection open without answering, as a network that
     * drops packets looks to the client (#199). One-shot, and only that request: the identity
     * lookup asks the same endpoint for different fields.
     */
    fun ignoreNextReachabilityCheck() {
        unansweredReachabilityChecks.set(1)
    }

    /**
     * Raises the page size until [reset], for a test with more than forty files: the client stops
     * listing after twenty pages, so at the default size it would never see the rest.
     */
    fun servePagesOf(size: Int) {
        maxPageSize = size
    }

    /** Makes the server answer 401 to [token], as Drive does once a token is no longer good. */
    fun revokeToken(token: String) {
        revoked += token
    }

    /**
     * True when no request is being served.
     *
     * One sample is not proof the client has stopped: a sync tick makes several blocking calls in
     * a row and is idle in the gaps between them. Callers waiting for the client to go quiet
     * should require this to hold over a window — see `DriveSyncE2eTest.awaitDriveQuiet`.
     */
    fun isIdle(): Boolean = openSockets.isEmpty()

    fun recordedCalls(): List<Call> = synchronized(calls) { calls.toList() }

    fun entries(): List<Entry> = synchronized(entries) { entries.values.toList() }

    fun entry(id: String): Entry? = entries[id]

    fun childrenOf(parentId: String): List<Entry> =
        entries().filter { !it.trashed && parentId in it.parents }

    /** The single entry named [name] whose parent is [parentId], or null. */
    fun child(parentId: String, name: String): Entry? =
        childrenOf(parentId).singleOrNull { it.name == name }

    /** Seeds a file directly, bypassing the API — for state a test needs to already exist. */
    fun seedFile(
        name: String,
        parentId: String,
        createdTime: Long,
        mimeType: String = "audio/mp4",
        content: ByteArray = ByteArray(0)
    ): Entry = newEntry(name, mimeType, mutableListOf(parentId), createdTime, content)

    fun seedFolder(name: String, parentId: String?): Entry = newEntry(
        name,
        FOLDER_MIME_TYPE,
        parentId?.let { mutableListOf(it) } ?: mutableListOf(),
        System.currentTimeMillis(),
        null
    )

    private fun newEntry(
        name: String,
        mimeType: String,
        parents: MutableList<String>,
        createdTime: Long,
        content: ByteArray?,
        appProperties: Map<String, String> = emptyMap()
    ): Entry {
        val entry = Entry(
            id = "file-" + ids.incrementAndGet(),
            name = name,
            mimeType = mimeType,
            parents = parents,
            createdTime = createdTime,
            content = content,
            appProperties = appProperties
        )
        entries[entry.id] = entry
        return entry
    }

    /**
     * Nothing may escape here. An uncaught exception on any thread kills the whole process on
     * Android, which would turn a dropped socket into an unexplained "Process crashed" instead of
     * a test failure.
     */
    private fun register(client: Socket) {
        openSockets += client
    }

    private fun unregister(client: Socket) {
        openSockets -= client
    }

    private fun serve(client: Socket) {
        try {
            // Without a read timeout a handler can sit in readLine() forever and outlive the
            // test that started it.
            client.soTimeout = READ_TIMEOUT_MS
            client.use { socket ->
                val input = socket.getInputStream().buffered()
                val request = readRequest(input) ?: return
                if (isReachabilityCheck(request) &&
                    unansweredReachabilityChecks.getAndUpdate { maxOf(0, it - 1) } > 0
                ) {
                    calls += Call(
                        request.method,
                        request.path,
                        request.query,
                        request.bearerToken(),
                        UNANSWERED
                    )
                    // Ends when the client gives up and hangs up, or when stop() closes it.
                    client.soTimeout = 0
                    while (input.read() != -1) Unit
                    return
                }
                val response = try {
                    handle(request)
                } catch (e: Exception) {
                    Response(500, error(500, "fake server failed: " + e.message))
                }
                calls += Call(
                    request.method,
                    request.path,
                    request.query,
                    request.bearerToken(),
                    response.status
                )
                write(socket.getOutputStream(), response)
            }
        } catch (e: Throwable) {
            android.util.Log.w("FakeDriveServer", "Dropped a request", e)
        } finally {
            unregister(client)
        }
    }

    private fun isReachabilityCheck(request: Request): Boolean =
        request.path.trimEnd('/').endsWith("/about") && request.query["fields"] == "kind"

    private fun handle(request: Request): Response {
        val token = request.bearerToken()
        if (token == null || token in revoked) {
            // Exactly how Drive reports a token it will not accept, which is what drives
            // DriveAuthManager's force-refresh-and-retry handler.
            return Response(401, error(401, "Invalid Credentials"))
        }

        val path = request.path.trimEnd('/')
        val isUpload = "upload/" in path || request.query.containsKey("uploadType")
        val method = request.method

        return when {
            path.endsWith("/about") && method == "GET" -> about()

            method == "PUT" && isUpload -> finishResumableUpload(request)

            method == "POST" && isUpload -> startUpload(request)

            path.endsWith("/files") && method == "GET" -> list(request)

            path.endsWith("/files") && method == "POST" ->
                created(createFromMetadata(JSONObject(request.bodyText()), null))

            method == "GET" -> get(fileIdOf(path))

            method == "PATCH" -> update(request, fileIdOf(path))

            method == "DELETE" -> delete(fileIdOf(path))

            else -> Response(404, error(404, "unsupported: " + method + " " + path))
        }
    }

    private fun fileIdOf(path: String): String = path.substringAfterLast('/')

    private fun about(): Response = Response(
        200,
        JSONObject().put(
            "user",
            JSONObject()
                .put("emailAddress", accountEmail)
                .put("permissionId", accountId)
        ).toString()
    )

    /**
     * The Drive client uploads media resumably: a POST carrying only the metadata, answered with
     * a `Location` to PUT the bytes to.
     */
    private fun startUpload(request: Request): Response {
        if (storageFull) {
            return Response(403, error(403, "The storage quota is exceeded", "storageQuotaExceeded"))
        }
        if (request.query["uploadType"] == "multipart") {
            // The other shape the client can take, kept so a future switch to direct upload does
            // not silently stop exercising this server. The body is multipart, not JSON, so it
            // must not be parsed as JSON before this branch is taken.
            val parts = multipartBodies(request)
            val meta = parts.firstOrNull()?.let { JSONObject(String(it, Charsets.UTF_8)) }
                ?: JSONObject()
            refusedBeforeStoring()?.let { return it }
            return completedUpload(createFromMetadata(meta, parts.getOrNull(1)))
        }

        val metadata = JSONObject(request.bodyText().ifBlank { "{}" })
        val uploadId = "upload-" + ids.incrementAndGet()
        uploadSessions[uploadId] = metadata
        return Response(
            status = 200,
            body = "",
            headers = mapOf(
                "Location" to (rootUrl + "upload/drive/v3/files?upload_id=" + uploadId)
            )
        )
    }

    private fun finishResumableUpload(request: Request): Response {
        val uploadId = request.query["upload_id"]
            ?: return Response(400, error(400, "no upload_id"))
        val metadata = uploadSessions.remove(uploadId)
            ?: return Response(404, error(404, "unknown upload session"))
        refusedBeforeStoring()?.let { return it }
        return completedUpload(createFromMetadata(metadata, request.body))
    }

    private fun refusedBeforeStoring(): Response? {
        val beforeAnswering = beforeRefusingNextUpload ?: return null
        beforeRefusingNextUpload = null
        beforeAnswering()
        return Response(500, error(500, "the upload never reached Drive"))
    }

    /**
     * The response to a stored upload — 500 instead of the entry when [failAfterNextUpload] armed
     * it, leaving the file on the server and the client believing the attempt failed.
     */
    private fun completedUpload(entry: Entry): Response {
        if (!failNextUploadResponse) return created(entry)
        failNextUploadResponse = false
        return Response(500, error(500, "the connection dropped after the bytes landed"))
    }

    private fun createFromMetadata(metadata: JSONObject, content: ByteArray?): Entry {
        val parents = metadata.optJSONArray("parents")?.let { array ->
            MutableList(array.length()) { array.getString(it) }
        } ?: mutableListOf()
        val appProperties = metadata.optJSONObject("appProperties")?.let { json ->
            json.keys().asSequence().associateWith { json.getString(it) }
        } ?: emptyMap()
        return newEntry(
            name = metadata.optString("name", "unnamed"),
            mimeType = metadata.optString("mimeType", "application/octet-stream"),
            parents = parents,
            createdTime = System.currentTimeMillis(),
            content = content,
            appProperties = appProperties
        )
    }

    private fun created(entry: Entry) = Response(200, entryJson(entry).toString())

    private fun get(id: String): Response {
        val entry = entries[id] ?: return Response(404, error(404, "File not found: " + id))
        return Response(200, entryJson(entry).toString())
    }

    private fun update(request: Request, id: String): Response {
        val entry = entries[id] ?: return Response(404, error(404, "File not found: " + id))
        request.query["removeParents"]?.split(",")?.filter { it.isNotBlank() }?.forEach {
            entry.parents.remove(it)
        }
        request.query["addParents"]?.split(",")?.filter { it.isNotBlank() }?.forEach {
            if (it !in entry.parents) entry.parents += it
        }
        val body = request.bodyText()
        if (body.isNotBlank()) {
            JSONObject(body).optString("name").takeIf { it.isNotEmpty() }?.let { entry.name = it }
        }
        return Response(200, entryJson(entry).toString())
    }

    private fun delete(id: String): Response {
        if (entries.remove(id) == null) return Response(404, error(404, "File not found: " + id))
        // Drive deletes a folder's contents with it, which is what makes a misplaced recovery
        // folder destructive rather than merely untidy. Walked with a queue off one snapshot
        // rather than recursively, so a large folder does not copy the whole map per node.
        val doomed = ArrayDeque(listOf(id))
        val remaining = entries().toMutableList()
        while (doomed.isNotEmpty()) {
            val parent = doomed.removeFirst()
            val children = remaining.filter { parent in it.parents }
            remaining -= children.toSet()
            children.forEach {
                entries.remove(it.id)
                doomed += it.id
            }
        }
        return Response(200, "{}")
    }

    /**
     * Paginated like Drive's own `files.list`, so `DriveCloudStorage`'s page loop is driven
     * rather than bypassed by a server that always answers in one page.
     */
    private fun list(request: Request): Response {
        val matcher = QueryMatcher(request.query["q"].orEmpty())
        val matched = entries()
            .filter(matcher::matches)
            .sortedBy { it.createdTime }

        // Capped far below what the client asks for (DriveCloudStorage requests 1000), so the
        // page loop and its MAX_PAGES guard are genuinely driven rather than answered in one page
        // every time. Drive would honour the requested size; answering with fewer is allowed, and
        // a fake that always fits everything in one page leaves that loop untested.
        val requested = request.query["pageSize"]?.toIntOrNull() ?: matched.size
        val pageSize = requested.coerceIn(1, maxPageSize)
        val from = request.query["pageToken"]?.toIntOrNull() ?: 0
        val page = matched.drop(from).take(pageSize)

        val files = JSONArray()
        page.forEach { files.put(entryJson(it)) }
        val body = JSONObject().put("files", files)
        val next = from + page.size
        if (next < matched.size) body.put("nextPageToken", next.toString())
        return Response(200, body.toString())
    }

    private fun entryJson(entry: Entry): JSONObject = JSONObject()
        .put("id", entry.id)
        .put("name", entry.name)
        .put("mimeType", entry.mimeType)
        .put("trashed", entry.trashed)
        .put("createdTime", rfc3339().format(Date(entry.createdTime)))
        .put("parents", JSONArray().apply { entry.parents.forEach { put(it) } })

    private fun error(code: Int, message: String, reason: String = "fake"): String = JSONObject()
        .put(
            "error",
            JSONObject()
                .put("code", code)
                .put("message", message)
                .put(
                    "errors",
                    JSONArray().put(JSONObject().put("message", message).put("reason", reason))
                )
        )
        .toString()

    /**
     * The handful of `q` clauses [DriveCloudStorage] actually sends. Unknown clauses fail loudly
     * rather than matching everything: a silently-ignored parent clause would turn a misplaced
     * folder into a passing test.
     */
    private class QueryMatcher(query: String) {
        private val clauses: List<(Entry) -> Boolean>

        init {
            val built = mutableListOf<(Entry) -> Boolean>()
            // `appProperties has { key='k' and value='v' }` carries its own " and ", so it has
            // to come out whole before the rest is split on that separator.
            val rest = APP_PROPERTY.replace(query) { match ->
                val key = unescape(match.groupValues[1])
                val value = unescape(match.groupValues[2])
                built += { entry: Entry -> entry.appProperties[key] == value }
                ""
            }
            built += rest.split(" and ")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map(::compile)
            clauses = built
        }

        fun matches(entry: Entry): Boolean = clauses.all { it(entry) }

        private companion object {
            val NAME = Regex("""name\s*=\s*'(.*)'""")
            val MIME_IS = Regex("""mimeType\s*=\s*'(.*)'""")
            val MIME_IS_NOT = Regex("""mimeType\s*!=\s*'(.*)'""")
            val IN_PARENTS = Regex("""'(.*)'\s+in\s+parents""")
            val TRASHED = Regex("""trashed\s*=\s*(true|false)""")
            val APP_PROPERTY = Regex(
                """appProperties\s+has\s*\{\s*key\s*=\s*'((?:\\.|[^'])*)'""" +
                    """\s+and\s+value\s*=\s*'((?:\\.|[^'])*)'\s*\}"""
            )

            fun compile(clause: String): (Entry) -> Boolean {
                NAME.matchEntire(clause)?.let { m ->
                    val name = unescape(m.groupValues[1])
                    return { it.name == name }
                }
                MIME_IS_NOT.matchEntire(clause)?.let { m ->
                    val mime = unescape(m.groupValues[1])
                    return { it.mimeType != mime }
                }
                MIME_IS.matchEntire(clause)?.let { m ->
                    val mime = unescape(m.groupValues[1])
                    return { it.mimeType == mime }
                }
                IN_PARENTS.matchEntire(clause)?.let { m ->
                    val parent = unescape(m.groupValues[1])
                    return { parent in it.parents }
                }
                TRASHED.matchEntire(clause)?.let { m ->
                    val trashed = m.groupValues[1].toBoolean()
                    return { it.trashed == trashed }
                }
                error("FakeDriveServer cannot evaluate the Drive query clause: '" + clause + "'")
            }

            /** Undoes the escaping [DriveCloudStorage] applies to query literals. */
            fun unescape(value: String): String =
                value.replace("""\'""", "'").replace("""\\""", """\""")
        }
    }

    private class Request(
        /**
         * The effective method. An `X-HTTP-Method-Override` header wins over the request line:
         * the Drive client tunnels PATCH through POST that way, because PATCH does not survive
         * every proxy — and a recovery move is a PATCH, so honouring it is not optional.
         */
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray
    ) {
        fun bearerToken(): String? =
            headers["authorization"]?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")

        fun bodyText(): String = String(body, Charsets.UTF_8)
    }

    private class Response(
        val status: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap()
    )

    private fun readRequest(input: InputStream): Request? {
        val requestLine = readLine(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null

        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.take(colon).trim().lowercase(Locale.US)] =
                    line.substring(colon + 1).trim()
            }
        }

        // The Drive client gzips request bodies and sends them chunked (google-api-client enables
        // GZipEncoding unless a request disables it), so neither framing is optional here.
        val raw = if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            readChunked(input)
        } else {
            readFixedLength(input, headers["content-length"]?.toIntOrNull() ?: 0)
        }
        val body = if (headers["content-encoding"]?.contains("gzip", ignoreCase = true) == true) {
            GZIPInputStream(raw.inputStream()).use { it.readBytes() }
        } else {
            raw
        }

        val target = parts[1]
        return Request(
            method = (headers["x-http-method-override"] ?: parts[0]).uppercase(Locale.US),
            path = target.substringBefore('?'),
            query = parseQuery(target.substringAfter('?', "")),
            headers = headers,
            body = body
        )
    }

    private fun readFixedLength(input: InputStream, length: Int): ByteArray {
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) break
            read += n
        }
        return body
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            // The size line may carry chunk extensions after a ';'.
            val size = readLine(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: break
            if (size == 0) break
            out.write(readFixedLength(input, size))
            readLine(input) // the CRLF that terminates the chunk
        }
        // Trailers, then the final empty line.
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
        }
        return out.toByteArray()
    }

    private fun parseQuery(raw: String): Map<String, String> =
        raw.split('&')
            .filter { it.isNotEmpty() }
            .associate {
                val key = it.substringBefore('=')
                val value = it.substringAfter('=', "")
                decode(key) to decode(value)
            }

    private fun decode(value: String): String = URLDecoder.decode(value, "UTF-8")

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return if (buffer.size() == 0) null else buffer.toString("UTF-8")
            if (c == '\n'.code) return buffer.toString("UTF-8").removeSuffix("\r")
            buffer.write(c)
        }
    }

    private fun write(output: OutputStream, response: Response) {
        val body = response.body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 " + response.status + " " + reason(response.status) + "\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n")
            append("Content-Length: " + body.size + "\r\n")
            response.headers.forEach { (name, value) -> append(name + ": " + value + "\r\n") }
            // One request per connection keeps the parser honest: no keep-alive framing to get
            // wrong, and the client reconnects happily.
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        else -> "Error"
    }

    /** Splits a `multipart/related` body into its parts' contents, in order. */
    private fun multipartBodies(request: Request): List<ByteArray> {
        val boundary = request.headers["content-type"]
            ?.substringAfter("boundary=", "")
            ?.trim('"', ' ')
            ?.takeIf { it.isNotEmpty() }
            ?: return emptyList()

        val delimiter = ("--" + boundary).toByteArray(Charsets.UTF_8)
        val body = request.body
        val bodies = mutableListOf<ByteArray>()
        var cursor = indexOf(body, delimiter, 0)
        while (cursor >= 0) {
            val partStart = cursor + delimiter.size
            if (partStart < body.size && body[partStart] == '-'.code.toByte()) break
            val headerEnd = indexOf(body, HEADER_END, partStart)
            if (headerEnd < 0) break
            val contentStart = headerEnd + HEADER_END.size
            val next = indexOf(body, delimiter, contentStart)
            if (next < 0) break
            // The CRLF before the next delimiter belongs to the framing, not the content.
            bodies += body.copyOfRange(contentStart, (next - 2).coerceAtLeast(contentStart))
            cursor = next
        }
        return bodies
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        outer@ for (i in from..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun rfc3339(): SimpleDateFormat =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

    companion object {
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        const val DEFAULT_ACCOUNT_ID = "fake-account-1"
        const val DEFAULT_ACCOUNT_EMAIL = "first@example.com"

        /** The [Call.status] of a request the server deliberately never answered. */
        const val UNANSWERED = 0

        private const val BACKLOG = 16

        /** Caps how long a handler can block reading, so none outlives the test that started it. */
        private const val READ_TIMEOUT_MS = 10_000

        /** Longer than [READ_TIMEOUT_MS], so stop() outlasts a handler blocked on a read. */
        private const val SHUTDOWN_TIMEOUT_MS = 15_000L
        private const val DRAIN_POLL_MS = 100L

        /** Deliberately tiny: see [list]. */
        private const val DEFAULT_MAX_PAGE_SIZE = 2

        private val HEADER_END = "\r\n\r\n".toByteArray(Charsets.UTF_8)
    }
}
