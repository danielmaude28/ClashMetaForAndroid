package com.github.kr328.clash

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.*
import java.io.File

class RootModeActivity : Activity() {
    private val scope = MainScope()
    private lateinit var output: TextView
    private val dir = "/data/local/tmp/cfaroot"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        output = TextView(this).apply { text = "Matikan VPN CFA dan Private DNS dulu." }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }
        fun button(label: String, action: suspend () -> String) {
            root.addView(Button(this).apply {
                text = label
                setOnClickListener {
                    scope.launch {
                        output.text = "Memproses..."
                        output.text = try { action() } catch (e: Exception) { "Error: ${e.message}" }
                    }
                }
            })
        }
        button("Mulai Mode Root") { start() }
        button("Berhenti") { su("sh $dir/cfr.sh stop") }
        button("Status") { su("sh $dir/cfr.sh status; tail -n 20 $dir/run.log") }
        root.addView(output)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun su(command: String): String = withContext(Dispatchers.IO) {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor()
        text
    }

    private suspend fun start(): String {
        val profile = withProfile { queryActive() } ?: return "Pilih profil aktif di CFA dulu."
        val source = File(filesDir, "imported/${profile.uuid}")
        val work = File(cacheDir, "rootmode")
        withContext(Dispatchers.IO) {
            work.deleteRecursively()
            source.copyRecursively(work, true)
            File(filesDir, "clash").listFiles()?.filter { it.isFile }?.forEach {
                it.copyTo(File(work, it.name), true)
            }
            val config = File(work, "config.yaml")
            config.writeText(patch(config.readText()))
            val abi = if (android.os.Build.SUPPORTED_ABIS[0] == "arm64-v8a") "arm64" else "armv7"
            listOf("cfr.sh" to "cfr.sh", "mihomo-$abi" to "mihomo").forEach { (asset, name) ->
                assets.open(asset).use { input -> File(work, name).outputStream().use { input.copyTo(it) } }
            }
        }
        return su(
            "[ -f $dir/cfr.sh ] && sh $dir/cfr.sh stop; mkdir -p $dir && " +
                "cp -r ${work.absolutePath}/. $dir/ && sh $dir/cfr.sh start"
        )
    }

    private fun patch(yaml: String): String {
        val drop = setOf("tproxy-port", "routing-mark", "ipv6", "tun", "interface-name")
        val lines = mutableListOf<String>()
        var skipping = false
        var inDns = false
        var hasDns = false
        var dnsIndent = 0
        for (line in yaml.lines()) {
            val top = line.isNotBlank() && !line[0].isWhitespace() && line[0] != '#' && line[0] != '-'
            if (top) {
                val key = line.substringBefore(':').trim()
                val inline = line.substringAfter(':', "").trim()
                skipping = key in drop || (key == "dns" && inline.isNotEmpty())
                inDns = key == "dns" && inline.isEmpty()
                if (inDns) {
                    hasDns = true
                    dnsIndent = 0
                    lines.add("dns:")
                    continue
                }
            }
            if (skipping) continue
            if (inDns && line.isNotBlank() && !line.trimStart().startsWith("#")) {
                val indent = line.takeWhile { it == ' ' }.length
                if (dnsIndent == 0) {
                    dnsIndent = indent
                    lines.add(" ".repeat(indent) + "enable: true")
                    lines.add(" ".repeat(indent) + "listen: 0.0.0.0:1053")
                }
                val key = line.trim().substringBefore(':')
                if (indent == dnsIndent && (key == "enable" || key == "listen")) continue
            }
            lines.add(line)
        }
        if (!hasDns) {
            lines.add("dns:\n  enable: true\n  listen: 0.0.0.0:1053\n  nameserver: [1.1.1.1, 8.8.8.8]")
        }
        lines.add("tproxy-port: 7894\nrouting-mark: 6666\nipv6: false")
        return lines.joinToString("\n") + "\n"
    }
}
