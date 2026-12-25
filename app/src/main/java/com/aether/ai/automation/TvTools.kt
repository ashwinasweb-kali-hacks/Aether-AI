package com.aether.ai.automation

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A new authenticated legacy ADB transport per command, with a bounded lifetime. */
class TvTools(context: Context) {
    private val prefs = context.getSharedPreferences("tv_profiles", Context.MODE_PRIVATE)
    private val discovery = TvDiscovery(context)
    private data class TvIdentity(val model: String, val serial: String, val version: String)
    private class Unreachable(message: String, cause: Throwable? = null) : IOException(message, cause)
    private class TvSession(val socket: Socket, val client: LegacyAdb, val endpoint: TvEndpoint, val identity: TvIdentity) : AutoCloseable {
        override fun close() { socket.close() }
    }
    val address get() = prefs.getString("address", "").orEmpty()
    val profiles: Map<String, String> get() = prefs.all.filterKeys { it.startsWith("profile:") }
        .mapKeys { it.key.removePrefix("profile:") }.mapValues { it.value.toString() }
    fun save(value: String, name: String = "") {
        val parts = value.trim().split(':')
        require(parts.size in 1..2 && parts[0].matches(Regex("[0-9A-Za-z.-]{1,253}")))
        require(parts.size == 1 || parts[1].toIntOrNull() in 1..65535)
        require(name.length <= 80)
        val address = value.trim()
        prefs.edit().putString("address", address).putString("profile:${name.trim().ifBlank { address }}", address).apply()
    }
    fun select(name: String) {
        val address = profiles[name] ?: error("TV profile unavailable.")
        prefs.edit().putString("address", address).apply()
    }

    private fun endpoint(value: String): TvEndpoint {
        val parts = value.trim().split(':')
        require(parts.size in 1..2 && parts[0].matches(Regex("[0-9A-Za-z.-]{1,253}")))
        val port = parts.getOrNull(1)?.toInt() ?: 5555
        require(port in 1..65535)
        return TvEndpoint(parts[0], port)
    }

    private fun open(endpoint: TvEndpoint): TvSession {
        val socket = Socket()
        try {
            try { socket.connect(InetSocketAddress(endpoint.host, endpoint.port), 3500) }
            catch (e: IOException) { throw Unreachable("TV at ${endpoint.address} is not reachable.", e) }
            socket.soTimeout = 8000
            val client = LegacyAdb(socket)
            try { client.connect() }
            catch (e: EOFException) { throw Unreachable("The TV disconnected before ADB authorization finished.", e) }
            socket.soTimeout = 18000
            val fields = client.checkedShell("getprop ro.product.model; getprop ro.serialno; getprop ro.build.characteristics; getprop ro.build.version.release").lines()
            val characteristic = fields.getOrNull(2).orEmpty().split(',')
            val tv = "tv" in characteristic || "television" in characteristic ||
                client.checkedShell("pm list features").contains("android.software.leanback")
            if (!tv) throw Unreachable("The detected ADB device is not an Android TV.")
            val identity = TvIdentity(fields.firstOrNull().orEmpty().ifBlank { "Android TV" }, fields.getOrNull(1).orEmpty(), fields.getOrNull(3).orEmpty())
            return TvSession(socket, client, endpoint, identity)
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    private fun remember(session: TvSession, previous: String, preferredName: String = "") {
        val address = session.endpoint.address
        val oldName = profiles.entries.firstOrNull { it.value == previous || it.value == address }?.key
        val name = preferredName.takeIf { it.isNotBlank() && !it.contains(':') && !it.matches(Regex("[0-9.]+")) }
            ?: oldName ?: session.identity.model
        val editor = prefs.edit().putString("address", address).putString("profile:$name", address)
            .putString("serial:$address", session.identity.serial)
        if (session.endpoint.serviceName.isNotBlank()) editor.putString("service:$address", session.endpoint.serviceName)
        editor.apply()
    }

    private suspend fun openSelected(preferred: String): TvSession {
        val previous = address
        val known = profiles.entries.firstOrNull { it.key.equals(preferred, true) }
        val explicit = preferred.takeIf { it.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?::[0-9]{1,5})?")) }
        val selected = known?.value ?: explicit ?: previous.takeIf { preferred.isBlank() }.orEmpty()
        val expectedSerial = prefs.getString("serial:$selected", "").orEmpty()
        val expectedService = prefs.getString("service:$selected", "").orEmpty()
        if (selected.isNotBlank()) {
            try {
                val session = open(endpoint(selected))
                if (expectedSerial.isNotBlank() && session.identity.serial != expectedSerial) {
                    session.close()
                    throw Unreachable("The saved TV address now belongs to a different device.")
                }
                remember(session, selected, known?.key.orEmpty())
                return session
            } catch (e: Unreachable) {
                if (explicit != null) throw e
                // A saved address can change after a router reboot. Rediscover only
                // before executing any command, and verify the saved TV identity.
            }
        }
        val found = discovery.discover()
        check(found.isNotEmpty()) { "No network ADB TV was discovered. Turn the TV on, connect it to this local network and enable its network ADB setting." }
        val matching = found.filter {
            (expectedService.isNotBlank() && it.serviceName == expectedService) ||
                (expectedSerial.isNotBlank() && it.serviceName.contains(expectedSerial)) ||
                (preferred.isNotBlank() && it.serviceName.contains(preferred, ignoreCase = true))
        }
        val candidates = matching.ifEmpty { found }
        if (candidates.size != 1) throw AutomationNeedsClarification("I found multiple network ADB devices: ${candidates.joinToString { it.address }}. Which TV address should I connect to?")
        val session = open(candidates.single())
        if (expectedSerial.isNotBlank() && session.identity.serial != expectedSerial) {
            session.close()
            error("The discovered TV does not match the saved device. Specify its address to authorize a different TV.")
        }
        remember(session, selected, known?.key.orEmpty())
        return session
    }

    suspend fun connect(preferred: String = ""): String = withContext(Dispatchers.IO) {
        openSelected(preferred).use {
            check(it.client.checkedShell("echo AETHER_READY") == "AETHER_READY") { "The TV connected but did not verify a control command." }
            "Connected to ${it.identity.model} at ${it.endpoint.address} (Android ${it.identity.version}). The TV is ready for control."
        }
    }

    suspend fun run(action: Action): String = withContext(Dispatchers.IO) {
        if (action.tool == "tv_connect") return@withContext connect(action.value)
        openSelected("").use { session ->
            val client = session.client
            fun shell(command: String) = client.checkedShell(command)
            val output = when (action.tool) {
                "device_info" -> "${session.identity.model}, Android ${session.identity.version}, connected at ${session.endpoint.address}."
                "apps" -> launchableApps(::shell).joinToString("\n") { pkg -> tvAppAliases.entries.firstOrNull { it.value == pkg }?.let { "${it.key}: $pkg" } ?: pkg }
                "volume" -> controlVolume(action.value, ::shell)
                "settings" -> launchActivity("am start -W -a android.settings.SETTINGS", ::shell)
                "ui_read" -> shell("uiautomator dump /data/local/tmp/aether-ui.xml >/dev/null && cat /data/local/tmp/aether-ui.xml").take(12000)
                "click", "long_press" -> {
                    require(action.target.isNotBlank())
                    val xml = shell("uiautomator dump /data/local/tmp/aether-ui.xml >/dev/null && cat /data/local/tmp/aether-ui.xml")
                    val parser = android.util.Xml.newPullParser()
                    parser.setInput(xml.reader())
                    data class Element(val id: String, val text: String, val description: String, val bounds: String)
                    val nodes = mutableListOf<Element>()
                    while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT && nodes.size < 600) {
                        if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "node" &&
                            parser.getAttributeValue(null, "enabled") == "true" && parser.getAttributeValue(null, "password") != "true" &&
                            parser.getAttributeValue(null, if (action.tool == "click") "clickable" else "long-clickable") == "true") {
                            nodes.add(Element(parser.getAttributeValue(null, "resource-id").orEmpty(),
                                parser.getAttributeValue(null, "text").orEmpty(), parser.getAttributeValue(null, "content-desc").orEmpty(),
                                parser.getAttributeValue(null, "bounds").orEmpty()))
                        }
                        parser.next()
                    }
                    val matches = nodes.filter { it.id == action.target }.ifEmpty { nodes.filter { it.text.equals(action.target, true) } }
                        .ifEmpty { nodes.filter { it.description.equals(action.target, true) } }
                    require(matches.size == 1) { "The TV does not expose one matching actionable element." }
                    val coordinates = Regex("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]").matchEntire(matches.single().bounds)
                        ?: error("TV element has no usable bounds.")
                    val x = (coordinates.groupValues[1].toInt() + coordinates.groupValues[3].toInt()) / 2
                    val y = (coordinates.groupValues[2].toInt() + coordinates.groupValues[4].toInt()) / 2
                    if (action.tool == "click") shell("input tap $x $y") else shell("input swipe $x $y $x $y 800")
                    shell("uiautomator dump /data/local/tmp/aether-ui.xml >/dev/null && cat /data/local/tmp/aether-ui.xml")
                    "TV action accepted and refreshed its accessible hierarchy."
                }
                "type" -> {
                    require(action.value.matches(Regex("[a-zA-Z0-9 @._-]{1,200}"))) { "This TV supports basic text input only." }
                    val escaped = action.value.replace(" ", "%s")
                    shell("input text '$escaped'")
                }
                "tv_reboot" -> client.shell("reboot")
                "open_app" -> {
                    val pkg = resolveTvApp(action.value, launchableApps(::shell))
                    val component = resolveLauncherComponent(pkg, ::shell)
                    launchActivity("am start -W -n '$component'", ::shell)
                }
                else -> {
                    val key = when (action.tool) {
                        "navigate", "tv_key" -> when(action.value) {
                            "home" -> 3; "back" -> 4; "up" -> 19; "down" -> 20; "left" -> 21; "right" -> 22; "select" -> 23; "power" -> 26; "sleep" -> 223; "wake" -> 224; else -> error("Unsupported TV navigation.")
                        }
                        "media" -> when(action.value) { "play" -> 126; "pause" -> 127; "next" -> 87; "previous" -> 88; else -> error("Unsupported TV media command.") }
                        else -> error("This TV tool is unavailable.")
                    }
                    shell("input keyevent $key")
                }
            }
            output.ifBlank { "TV accepted the ADB command." }.take(12000)
        }
    }

    private fun launchableApps(shell: (String) -> String): List<String> {
        val packages = linkedSetOf<String>()
        for (category in listOf("LEANBACK_LAUNCHER", "LAUNCHER")) {
            val text = runCatching { shell("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.$category") }.getOrDefault("")
            text.lineSequence().map(String::trim).filter { tvComponentPattern.matches(it) }
                .map { it.substringBefore('/') }.forEach(packages::add)
        }
        if (packages.isEmpty()) {
            shell("pm list packages").lineSequence().filter { it.startsWith("package:") }
                .map { it.removePrefix("package:").trim() }.filter { tvPackagePattern.matches(it) }.forEach(packages::add)
        }
        return packages.sorted()
    }

    private fun resolveLauncherComponent(pkg: String, shell: (String) -> String): String {
        require(tvPackagePattern.matches(pkg))
        for (category in listOf("LEANBACK_LAUNCHER", "LAUNCHER")) {
            val response = runCatching { shell("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.$category -p $pkg") }.getOrDefault("")
            val component = response.lineSequence().map(String::trim).firstOrNull { it.startsWith("$pkg/") && tvComponentPattern.matches(it) }
            if (component != null) return component
        }
        error("The installed TV app has no launchable activity.")
    }

    private fun launchActivity(command: String, shell: (String) -> String): String {
        val result = shell(command)
        check(!Regex("(?i)error:|exception|unable to resolve").containsMatchIn(result)) { result.take(300) }
        return "Opened the requested TV screen."
    }

    private fun controlVolume(request: String, shell: (String) -> String): String {
        if (request in setOf("mute", "unmute")) {
            fun muted(): Boolean? = runCatching {
                Regex("(?i)Muted:\\s*(true|false)").find(shell("dumpsys audio | grep -A 2 STREAM_MUSIC"))?.groupValues?.get(1)?.toBoolean()
            }.getOrNull()
            val before = muted() ?: error("The TV does not expose its mute state.")
            val wanted = request == "mute"
            if (before != wanted) shell("input keyevent 164")
            check(muted() == wanted) { "The TV did not confirm the requested mute state." }
            return if (wanted) "TV muted." else "TV unmuted."
        }
        val prefixes = listOf("media volume --stream 3", "cmd media_session volume --stream 3")
        val available = prefixes.firstNotNullOfOrNull { prefix ->
            runCatching { parseTvVolume(shell("$prefix --get")) }.getOrNull()?.let { prefix to it }
        }
        if (available == null) {
            val key = when(request) { "up" -> 24; "down" -> 25; else -> error("This TV does not expose absolute volume.") }
            shell("input keyevent $key")
            return "TV accepted the volume key."
        }
        val (prefix, current) = available
        val target = tvVolumeTarget(current, request)
        if (target != current.index) shell("$prefix --set $target")
        val result = parseTvVolume(shell("$prefix --get")) ?: error("The TV did not report its new volume.")
        check(result.index == target) { "The TV reported volume ${result.index}, but ${target} was requested." }
        val percentage = if (result.maximum == result.minimum) 0 else ((result.index - result.minimum) * 100 + (result.maximum - result.minimum) / 2) / (result.maximum - result.minimum)
        return "TV volume is $percentage%."
    }
}

data class TvVolume(val index: Int, val minimum: Int, val maximum: Int)
fun parseTvVolume(output: String): TvVolume? {
    val match = Regex("(?i)volume is (\\d+) in range \\[(\\d+)\\.\\.(\\d+)\\]").find(output) ?: return null
    val (index, min, max) = match.destructured
    return TvVolume(index.toInt(), min.toInt(), max.toInt()).takeIf { it.minimum <= it.maximum && it.index in it.minimum..it.maximum }
}

fun tvVolumeTarget(current: TvVolume, request: String): Int = when(request) {
    "up" -> (current.index + 1).coerceAtMost(current.maximum)
    "down" -> (current.index - 1).coerceAtLeast(current.minimum)
    else -> current.minimum + ((current.maximum - current.minimum) * request.toInt().also { require(it in 0..100) } + 50) / 100
}

private val tvPackagePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")
private val tvComponentPattern = Regex("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+")
private val tvAppAliases = linkedMapOf(
    "YouTube" to "com.google.android.youtube.tv",
    "YouTube Music" to "com.google.android.youtube.tvmusic",
    "Netflix" to "com.netflix.ninja",
    "Prime Video" to "com.amazon.amazonvideo.livingroom",
    "Hotstar" to "in.startv.hotstar",
    "JioHotstar" to "in.startv.hotstar",
    "Disney Hotstar" to "in.startv.hotstar",
    "SonyLIV" to "com.sonyliv",
    "Spotify" to "com.spotify.tv.android",
    "Play Store" to "com.android.vending",
    "VLC" to "org.videolan.vlc",
    "NetMirror" to "app.netmirror.newtv"
)

fun resolveTvApp(value: String, packages: List<String>): String {
    val name = value.trim()
    require(name.isNotBlank()) { "Which TV app should I open?" }
    packages.firstOrNull { it.equals(name, true) }?.let { return it }
    fun normalized(text: String) = text.lowercase().filter(Char::isLetterOrDigit)
    val key = normalized(name)
    tvAppAliases.entries.firstOrNull { normalized(it.key) == key && it.value in packages }?.let { return it.value }
    val matches = packages.filter { normalized(it.substringAfterLast('.')) == key }.ifEmpty {
        packages.filter { normalized(it).contains(key) }
    }
    require(matches.size == 1) { "I couldn't identify one installed TV app named $name. Ask me to list the TV apps." }
    return matches.single()
}

private class LegacyAdb(private val socket: Socket) {
    private val wire = AdbWire(socket.getInputStream(), socket.getOutputStream())
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "aether_tv_adb"
    fun connect() {
        if (!store.containsAlias(alias)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048).setDigests(KeyProperties.DIGEST_NONE)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1).build())
                generateKeyPair()
            }
        }
        wire.send("CNXN", 0x01000000, 4096, "host::aether\u0000".toByteArray())
        var signatureAttempts = 0
        var publicKeySent = false
        repeat(5) {
            val packet = try { wire.receive() }
            catch (e: SocketTimeoutException) {
                if (publicKeySent) error("The TV did not finish ADB authorization. Turn it on and accept the debugging prompt before connecting again.")
                error("The TV opened the network connection but did not respond to ADB. Check that it is still powered on and network debugging is enabled.")
            }
            if (packet.command == "CNXN") return
            check(packet.command == "AUTH" && packet.a == 1 && packet.data.size == 20) { "TV requires a different ADB pairing protocol." }
            if (signatureAttempts == 0 || (publicKeySent && signatureAttempts == 1)) {
                val prefix = byteArrayOf(0x30,0x21,0x30,0x09,0x06,0x05,0x2b,0x0e,0x03,0x02,0x1a,0x05,0x00,0x04,0x14)
                val signer = Signature.getInstance("NONEwithRSA")
                signer.initSign(store.getKey(alias, null) as java.security.PrivateKey)
                signer.update(prefix + packet.data)
                wire.send("AUTH", 2, 0, signer.sign())
                signatureAttempts++
            } else if (!publicKeySent) {
                wire.send("AUTH", 3, 0, publicKey())
                publicKeySent = true
                socket.soTimeout = 45000
            } else error("TV authorization declined.")
        }
        error("TV authentication failed.")
    }
    private fun publicKey(): ByteArray {
        val key = store.getCertificate(alias).publicKey as RSAPublicKey
        val mod = key.modulus
        val radix = BigInteger.ONE.shiftLeft(32)
        val inverse = mod.mod(radix).modInverse(radix).negate().mod(radix).toInt()
        fun little(value: BigInteger): ByteArray = value.toByteArray().reversedArray().copyOf(256)
        val rr = BigInteger.ONE.shiftLeft(4096).mod(mod)
        val data = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN).putInt(64).putInt(inverse)
            .put(little(mod)).put(little(rr)).putInt(key.publicExponent.toInt()).array()
        return (Base64.encodeToString(data, Base64.NO_WRAP) + " aether@phone\u0000").toByteArray()
    }
    fun checkedShell(command: String): String {
        val raw = shell("$command; echo AETHER_EXIT:\$?")
        val marker = Regex("AETHER_EXIT:(\\d+)\\s*$").find(raw) ?: error("TV did not report command status.")
        check(marker.groupValues[1] == "0") { raw.substring(0, marker.range.first).trim().take(300).ifBlank { "TV command failed." } }
        return raw.substring(0, marker.range.first).trim()
    }
    fun shell(command: String): String = wire.shell(command)
}
