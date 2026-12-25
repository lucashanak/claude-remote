package com.clauderemote.ui

import com.clauderemote.connection.SshSessionHelper
import com.clauderemote.model.*
import com.clauderemote.session.ClosedEntry
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.ClosedRecord
import com.clauderemote.session.service.ExecChannels
import com.clauderemote.session.service.ExecKind
import com.clauderemote.session.service.ExecResult
import com.clauderemote.session.service.NotifyKeys
import com.clauderemote.session.service.Pace
import com.clauderemote.session.service.PromptFingerprint
import com.clauderemote.session.service.PromptKind
import com.clauderemote.session.service.RemoteExec
import com.clauderemote.session.service.StatusService
import com.clauderemote.storage.FakeKeyValueStore
import com.clauderemote.storage.ServerStorage
import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.FakeSession
import com.jcraft.jsch.Session
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.InputStream
import java.time.Instant

/** Invented servers, sessions and server answers for [ScreenGalleryTest]. Nothing here names a real box or person. */
internal object GalleryData {
    val now = System.currentTimeMillis()
    private const val MIN = 60_000L

    val atlas = SshServer(
        id = "srv-atlas", name = "atlas", host = "atlas.example.net", username = "dev", favorite = true,
        defaultFolder = "~/projekty/eshop", recentFolders = listOf("~/projekty/eshop", "~/projekty/fakturace", "~/web/blog"),
        tailscaleHost = "100.64.0.7", transport = ServerTransport.AUTO, authMethod = AuthMethod.KEY,
        startupCommand = "source ~/.profile", snippets = listOf("/compact", "git status"),
        portForwards = listOf(PortForward(localPort = 8080, remotePort = 80)),
    )
    val borealis = SshServer(id = "srv-borealis", name = "borealis", host = "192.0.2.15", port = 2222, username = "ubuntu", defaultFolder = "~")
    val longServer = SshServer(
        id = "srv-long", name = "produkcni-server-stredni-evropa-zalozni-datacentrum", useCloudflareProxy = true,
        host = "ssh-produkcni-server-stredni-evropa.zalozni-datacentrum.example.net", username = "spravce-aplikaci",
        defaultFolder = "/srv/www/zakaznici/priklad-s-velmi-dlouhym-nazvem/aplikace/backend",
    )
    val servers = listOf(atlas, borealis)
    val manyServers = listOf(atlas, borealis, longServer) + (1..5).map { SshServer(id = "srv-n$it", name = "uzel-$it", host = "uzel$it.example.net", username = "dev") }

    val opus = ClaudeAccount("default", "jana@priklad.cz", "Příklad s.r.o.", "team", true, now + 40 * 24 * 60 * MIN)
    val second = ClaudeAccount("petr-example.org", "petr@example.org", "", "max", false, now + 3 * 24 * 60 * MIN)
    val third = ClaudeAccount(
        "velmi.dlouha.adresa.uzivatele", "velmi.dlouha.adresa.uzivatele@oddeleni-vyvoje.example.com",
        "Organizace s opravdu dlouhým názvem a diakritikou", "enterprise", false, now - 2 * 24 * 60 * MIN,
    )
    val accounts = listOf(opus, second, third)

    fun session(
        id: String, server: SshServer, folder: String, alias: String = "", mode: ClaudeMode = ClaudeMode.YOLO,
        model: ClaudeModel = ClaudeModel.OPUS, status: SessionStatus = SessionStatus.ACTIVE, ageMin: Long = 45, account: String? = null,
    ) = ClaudeSession(
        id = id, server = server, folder = folder, mode = mode, model = model,
        tmuxSessionName = TmuxNameParser.build(server.name, folder, mode == ClaudeMode.YOLO, alias),
        connectionType = ConnectionType.SSH, status = status, connectedAt = now - ageMin * MIN, alias = alias,
        claudeSessionId = "00000000-0000-4000-8000-" + id.hashCode().toUInt().toString().padStart(12, '0'),
        accountSlug = account,
    )

    val sessions = listOf(
        session("s1", atlas, "~/projekty/eshop", "košík"),
        session("s2", atlas, "~/projekty/eshop", "platby", ageMin = 130, account = second.slug),
        session("s3", atlas, "~/projekty/fakturace", mode = ClaudeMode.PLAN, model = ClaudeModel.SONNET, ageMin = 8),
        session("s4", atlas, "~/web/blog", "překlad článků", mode = ClaudeMode.NORMAL, ageMin = 2900),
        session("s5", borealis, "~/infra", "zálohy", model = ClaudeModel.FABLE, ageMin = 600),
        session("s6", borealis, "~/infra/monitoring", mode = ClaudeMode.AUTO, status = SessionStatus.DISCONNECTED, ageMin = 20),
    )
    /** The open tab of Jarvis: his conversation shows in the Velín. */
    val jarvis = session("sj", atlas, "~/jarvis", "jarvis", ageMin = 400).copy(tmuxSessionName = com.clauderemote.session.QuickAccess.JARVIS_TMUX_NAME)
    val activities = mapOf(
        "s1" to SessionActivity.APPROVAL_NEEDED, "s2" to SessionActivity.WORKING, "s3" to SessionActivity.WAITING_FOR_INPUT,
        "s4" to SessionActivity.IDLE, "s5" to SessionActivity.APPROVAL_NEEDED, "s6" to SessionActivity.DISCONNECTED,
    )
    val remotes = listOf(remote(atlas, "~/projekty/mapy", "dlaždice", 3), remote(atlas, "~/projekty/eshop", "testy", 90), remote(borealis, "~/data", "", 4000))
    val priorities = mapOf(atlas.id to setOf(sessions[1].tmuxSessionName))

    private val longNames = listOf(
        "nejneobhospodařovávatelnějšímiintegracemi", "velmi-dlouhy-alias-bez-mezer-ktery-se-nikam-nevejde-2026",
        "Příliš žluťoučký kůň úpěl ďábelské ódy", "refaktoring_platebni_brany_a_vsech_navazujicich_sluzeb", "a", "oprava chyb",
    )
    private val folders = listOf(
        "~/projekty/eshop", "/srv/www/zakaznici/priklad-s-velmi-dlouhym-nazvem/aplikace/backend/moduly/objednavky",
        "~/projekty/informacni-system-pro-spravu-nemovitosti-a-najemniku", "~/web/blog", "~/dokumenty/Účetnictví 2026",
    )
    val manySessions = (0 until 30).map { i ->
        session(
            "m$i", manyServers[i % 3], folders[i % folders.size], longNames[i % longNames.size].let { if (i < 6) it else "$it $i" },
            mode = ClaudeMode.entries[i % ClaudeMode.entries.size], model = ClaudeModel.selectable[i % ClaudeModel.selectable.size],
            status = if (i % 7 == 6) SessionStatus.DISCONNECTED else SessionStatus.ACTIVE, ageMin = 7L + i * i * 13, account = accounts[i % 3].slug.takeIf { i % 3 != 0 },
        )
    }
    val manyActivities = manySessions.mapIndexed { i, s ->
        s.id to if (s.status == SessionStatus.DISCONNECTED) SessionActivity.DISCONNECTED else SessionActivity.entries[i % 4]
    }.toMap()
    val manyRemotes = (0 until 12).map { remote(manyServers[it % 3], folders[it % folders.size], "vzdálená ${longNames[it % longNames.size]}", 5L + it * 70) }
    val manyPriorities = mapOf(atlas.id to setOf(manySessions[0].tmuxSessionName, manySessions[3].tmuxSessionName), longServer.id to setOf(manySessions[2].tmuxSessionName))

    fun remote(server: SshServer, folder: String, alias: String, ageMin: Long) = RemoteSession(
        server, TmuxSession(TmuxNameParser.build(server.name, folder, true, alias), 1, false, ((now - ageMin * MIN) / 1000).toString(), (now - ageMin * MIN / 2) / 1000),
    )

    /** The open tabs as their servers list them; the last one is not listed (yet), so its last activity is unknown. */
    fun listed(tabs: List<ClaudeSession>) = tabs.dropLast(1).mapIndexed { i, t ->
        RemoteSession(t.server, TmuxSession(t.tmuxSessionName, 1, true, (t.connectedAt / 1000).toString(), (now - (i * i * 37L + 1) * MIN) / 1000))
    }

    /** The session map of the top bar and the side panel, built as TerminalScreen does. */
    fun items(tabs: List<ClaudeSession>, remotes: List<RemoteSession>): Map<String, List<SessionItem>> {
        fun leaf(folder: String) = folder.trimEnd('/').substringAfterLast('/').ifBlank { folder }
        val own = tabs.map { SessionItem(it.id, it.alias.ifBlank { leaf(it.folder) + if (it.mode == ClaudeMode.YOLO) " ⚡" else "" }, leaf(it.folder), true, it.status, it, null) }
        val others = remotes.map {
            val p = TmuxNameParser.parse(it.tmuxSession.name, it.server.name)
            SessionItem(it.tmuxSession.name, p.alias.ifBlank { p.folder + if (p.isYolo) " ⚡" else "" }, leaf(p.folder), false, null, null, it)
        }
        return (own + others).groupBy { it.folder }.toSortedMap()
    }

    fun closed(name: String, alias: String, ageMin: Long, by: String?, title: String?, account: String? = null, reason: String? = null) = ClosedEntry(
        atlas.id, atlas.name,
        ClosedRecord(
            v = 1, at = Instant.ofEpochMilli(now - ageMin * MIN).toString(), tmuxName = TmuxNameParser.build(atlas.name, "~/projekty/$name", true, alias),
            sessionId = "11111111-1111-4111-8111-111111111111", launchSessionId = null, transcript = null, cwd = "/home/dev/projekty/$name",
            folder = "/home/dev/projekty/$name", account = account, model = "OPUS", mode = "YOLO", flags = emptyList(), effort = null,
            claudeVersion = null, title = title, pid = null, by = by, durable = true, reason = reason,
        ),
    )
    const val OWN = "app:desktop-galerie"
    val closedEntries = listOf(
        closed("eshop", "doprava", 4, OWN, "Přidat výběr dopravce do košíku"),
        closed("mapy", "", 95, "app:android-jiny", null, second.slug),
        closed("fakturace", "export", 60 * 26, "jarvis", "Export faktur do XML pro účetní", reason = "hotovo, čistý strom"),
        closed("informacni-system-pro-spravu-nemovitosti", longNames[1], 60 * 80, "prune", "Dlouhý název konverzace, který se na jeden řádek telefonu určitě nevejde"),
    )

    val history = listOf(
        ClaudeHistorySession(atlas, "h1", "/home/dev/projekty/eshop", (now - 12 * MIN) / 1000, "Proč se po přihlášení ztratí obsah košíku?"),
        ClaudeHistorySession(atlas, "h2", "/home/dev/projekty/fakturace", (now - 300 * MIN) / 1000, "Napiš testy na zaokrouhlování DPH"),
        ClaudeHistorySession(borealis, "h3", "/home/ubuntu/infra", (now - 5000 * MIN) / 1000, ""),
    )
    val manyHistory = (0 until 30).map {
        ClaudeHistorySession(manyServers[it % 3], "hm$it", folders[it % folders.size], (now - it * it * 40 * MIN) / 1000, "${longNames[it % longNames.size]}: projdi celý modul a navrhni, co jde zjednodušit, aniž by se změnilo chování ($it)")
    }

    val dirTree = tree(listOf("eshop" to true, "fakturace" to true, "mapy" to true, "archiv" to false, "poznámky" to false, ".cache-nastroju" to false))
    val longTree = tree((0 until 40).map { "${longNames[it % longNames.size].replace(' ', '-')}-$it" to (it % 3 == 0) })
    private fun tree(dirs: List<Pair<String, Boolean>>): RemoteDirTree {
        val kids = dirs.mapIndexed { i, (n, p) -> RemoteDirEntry("~/projekty/$n", n, p, (now - i * 700 * MIN) / 1000) }
        return RemoteDirTree("~/projekty", mapOf("~/projekty" to kids), setOf("~/projekty"))
    }

    /** `===slug` blocks of AccountService. */
    fun accountsAnswer(list: List<ClaudeAccount>) = list.joinToString("\n") {
        "===${it.slug}\n{\"email\":\"${it.email}\",\"orgName\":\"${it.orgName}\",\"subscriptionType\":\"${it.subscriptionType}\"}\n\"refreshTokenExpiresAt\":${it.loginExpiresAtMs}"
    }

    fun usageAnswer(five: Int, week: Int, fable: Int): String {
        fun at(min: Long) = Instant.ofEpochMilli(now + min * MIN).toString()
        return """{"five_hour":{"utilization":$five,"resets_at":"${at(95)}"},"seven_day":{"utilization":$week,"resets_at":"${at(4000)}"},""" +
            """"seven_day_fable":{"utilization":$fable,"resets_at":"${at(4000)}"},"cedar_ember":{"next_grant_id":"g1","grants":[""" +
            """{"id":"g1","label":"Reset","clears":["five_hour","seven_day"],"resets_left":1,"resets_total":2,"ends_at":"${at(9000)}","usable_now":true}]}}"""
    }

    private fun ago(min: Long) = now - min * MIN
    val jarvisTasks = """[
      {"id":"t-1","title":"Opravit ztrátu košíku po přihlášení","to":"${sessions[0].tmuxSessionName}","ac":"test košíku prochází","state":"open","status":["čeká na tebe","chce spustit migraci"],"created":${ago(50)},"by":"jana"},
      {"id":"t-2","title":"Export faktur do XML pro účetní včetně všech oprav z minulého měsíce a kontroly součtů","to":"${sessions[2].tmuxSessionName}","state":"open","status":["ke kontrole","hotovo za 12 min"],"created":${ago(200)}},
      {"id":"t-3","title":"Zálohy na druhý disk","to":"${sessions[4].tmuxSessionName}","state":"open","status":["běží",null],"created":${ago(20)}},
      {"id":"t-4","title":"Aktualizovat závislosti blogu","state":"failed","status":["selhalo","build neprošel"],"created":${ago(1500)},"closedAt":${ago(1400)}},
      {"id":"t-5","title":"Popis nasazení","state":"done","status":["hotovo",null],"created":${ago(3000)},"closedAt":${ago(2900)}}]"""
    val jarvisWatches = """[{"id":"w1","kind":"stop","target":"platby","state":"open","created":${ago(15)}},{"id":"w2","kind":"usage","acctName":"petr","below":20,"state":"open","created":${ago(70)}}]"""
    val jarvisProposals = """[
      {"id":"m-1","kind":"mail","target":"${sessions[1].tmuxSessionName}","title":"Zpráva","detail":"Než budeš pokračovat, ulož rozdělanou práci a pusť testy plateb. Výsledek mi napiš jednou větou.","created":${ago(3)},"expires":${now + 7 * MIN}},
      {"id":"x-1","kind":"close","target":"${sessions[3].tmuxSessionName}","title":"Zavřít překlad článků: hotovo, čistý strom.","detail":"účet jana@priklad.cz · poslední práce před 2 dny","created":${ago(9)},"expires":${now + 1 * MIN}}]""" +
        "\n__cr_mail__\n{\"off\":false,\"messages\":[]}\n__cr_now__ $now\n"
    val jarvisAccount = """{"slot":"default","email":"jana@priklad.cz","fiveHour":42,"sevenDay":71,"autopick":"on",""" +
        """"candidates":[{"slot":"default","email":"jana@priklad.cz","fiveHour":42,"sevenDay":71,"ageS":60},{"slot":"petr-example.org","email":"petr@example.org","fiveHour":5,"sevenDay":18,"ageS":1900}],""" +
        """"lastSwitch":{"at":${ago(300)},"from":"petr-example.org","to":"default","why":"docházel týdenní limit"}}"""

    val terminalText = """
        ❯ oprav ztrátu košíku po přihlášení

        ● Podívám se, kde se košík ukládá.

        ● Read(src/kosik/uloziste.ts)
          ⎿  Read 142 lines

        ● Bash(npm test -- kosik)
          ⎿  Tests: 1 failed, 23 passed

        ✻ Pracuji… (1m 12s · ↓ 3.4k tokens · esc to interrupt)
    """.trimIndent()
}

/** How the invented server answers. */
internal enum class Answers { OK, EMPTY, FAIL, PENDING }

/**
 * A real [SessionOrchestrator] whose every exec ends in [reply]: no socket is ever opened, so screens that read the
 * server by themselves (accounts, usage, Velín) draw the state [answers] asks for.
 */
internal class GalleryRig(servers: List<SshServer>, private val answers: Answers = Answers.OK, private val accounts: List<ClaudeAccount> = GalleryData.accounts) {
    val store = FakeKeyValueStore()
    val orch: SessionOrchestrator

    init {
        val storage = ServerStorage(store).apply { saveServers(servers) }
        orch = SessionOrchestrator(storage, TabManager())
        orch.jarvisAlerts.presence = { false } // else the opened Jarvis tab acknowledges the alerts away
        val reg = orch.connectionRegistry
        reg.remoteExec = object : RemoteExec {
            override suspend fun run(serverId: String, cmd: String, stdin: ByteArray?, totalMs: Long, kind: ExecKind, paceStdin: Pace) =
                ExecResult(answer(cmd), 0)
        }
        SshSessionHelper.execChannelsProvider = {
            object : ExecChannels {
                override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (Channel) -> T): T = error("gallery: no channels")
                override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (Session) -> T): T {
                    if (answers == Answers.PENDING) awaitCancellation()
                    if (answers == Answers.FAIL) throw java.io.IOException("server neodpovídá")
                    return block(FakeSession { AnswerChannel(::reply) })
                }
            }
        }
        SshSessionHelper.fallbackRunner = null
    }

    fun close() {
        SshSessionHelper.execChannelsProvider = null
    }

    private suspend fun answer(cmd: String): String {
        if (answers == Answers.PENDING) awaitCancellation()
        if (answers == Answers.FAIL) throw java.io.IOException("server neodpovídá")
        return reply(cmd)
    }

    private fun reply(cmd: String): String {
        val full = answers == Answers.OK
        return when {
            "/usage" in cmd && ".credentials.json" in cmd -> when {
                "petr" in cmd -> GalleryData.usageAnswer(5, 18, 9)
                "velmi" in cmd -> GalleryData.usageAnswer(100, 97, 100)
                else -> GalleryData.usageAnswer(42, 71, 88)
            }
            "===" in cmd -> if (full) GalleryData.accountsAnswer(accounts) else ""
            "cr-task list" in cmd -> if (full) GalleryData.jarvisTasks else "[]"
            "cr-task watches" in cmd -> if (full) GalleryData.jarvisWatches else "[]"
            "cr-jarvis proposals" in cmd -> if (full) GalleryData.jarvisProposals else "[]\n__cr_mail__\n{\"messages\":[]}\n__cr_now__ ${GalleryData.now}\n"
            "cr-task show" in cmd -> """{"mail":["m-7 delivered"]}"""
            "jarvis/mode" in cmd -> "normal"
            "status.json" in cmd -> if (full) GalleryData.jarvisAccount else "null"
            "jarvis/accounts" in cmd -> (if (full) "default\npetr-example.org\n" else "") + "__cr_end__"
            else -> ""
        }
    }

    /** The state of the open tabs: their activity and, for a waiting one, the prompt the inbox shows. */
    fun show(sessions: List<ClaudeSession>, activities: Map<String, SessionActivity>) {
        val status = field(orch, "statusService") as StatusService
        flow<Map<String, SessionActivity>>(orch.sessionActivities).value = activities
        sessions.filter { activities[it.id] == SessionActivity.APPROVAL_NEEDED }.forEachIndexed { i, s ->
            val at = GalleryData.now - (i + 1) * 130_000L
            val (ev, kind, text) = when (i % 3) {
                0 -> Triple("perm", PromptKind.PERMISSION, "Bash: rm -rf dist && npm run migrate -- --force")
                1 -> Triple("ask", PromptKind.QUESTION, "Kam mám ukládat zálohy? [Druhý disk, Vzdálené úložiště, Obojí]")
                else -> Triple("perm", PromptKind.PERMISSION, "Read: src/nastaveni/konfigurace.json")
            }
            status.promptTokens.note(s.id, PromptFingerprint(NotifyKeys.hook(ev, s.tmuxSessionName, at), kind), at, text)
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun <T> flow(f: Any): MutableStateFlow<T> = f as MutableStateFlow<T>

        fun field(of: Any, name: String): Any = of.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(of)
    }
}

/** An exec channel that answers its command at once. */
private class AnswerChannel(private val reply: (String) -> String) : ChannelExec() {
    private var cmd = ""
    private val out by lazy { reply(cmd).byteInputStream() }
    override fun setCommand(command: String) { cmd = command }
    override fun setInputStream(`in`: InputStream?) {}
    override fun getInputStream(): InputStream = out
    override fun connect(connectTimeout: Int) {}
    override fun getExitStatus(): Int = 0
    override fun getSession(): Session = throw com.jcraft.jsch.JSchException("no session")
    override fun disconnect() {}
}
