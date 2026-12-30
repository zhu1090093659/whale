package dev.dsh.whale.core

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

// Desktop JVM has no android.net.http stack. Use a real verified QUIC socket, never a production mobile dependency.
internal class LoopbackQuicRuntime(private val mode: String) : DirectDialer {
    override fun start(scope: CoroutineScope, target: DirectTarget, bond: RouteBond) {
        require(target.uri.host == "127.0.0.1")
        val root = File(requireNotNull(System.getenv("WHALE_QUIC_TEST")))
        val client = ProcessBuilder(File(root, System.getenv("WHALE_DEVICE_BIN") ?: "quic-test.exe").absolutePath,
            "-test.run=^TestDirectClientPipe$").apply {
            environment()["WHALE_DEVICE_ADDR"] = target.uri.rawAuthority
            environment()["WHALE_DEVICE_MODE"] = mode
            environment()["WHALE_DEVICE_CA"] = File(root, "ca.crt").absolutePath
        }.redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val packets = Channel<String>(64)
        val lane = BondLane("quic") { packets.trySend(it).isSuccess }
        scope.launch(Dispatchers.IO) {
            try {
                client.outputStream.bufferedWriter().use { out ->
                    out.write(target.preface + "\n"); out.flush()
                    for (s in packets) { out.write(s + "\n"); out.flush() }
                }
            } finally {
                if (!client.waitFor(3, TimeUnit.SECONDS)) client.destroyForcibly().waitFor()
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                client.inputStream.bufferedReader().use { input ->
                    check(input.readLine() == "WQ1 OK") { "desktop QUIC handshake failed" }
                    bond.up(lane)
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.startsWith("W1.")) bond.receive(lane, line)
                    }
                }
            } finally { bond.down(lane); packets.close() }
        }
    }
}
