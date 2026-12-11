package ai.hermes.glasses.net

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Sends this app's recent logcat to the notebook relay, so taps can be diagnosed without ADB. */
object RemoteLog {
    fun uploadLater(bridgeUrl: String, key: String, delayMs: Long) {
        Thread {
            runCatching {
                Thread.sleep(delayMs)
                val logs = Runtime.getRuntime()
                    .exec(arrayOf("logcat", "-d", "-t", "300", "-v", "time", "HermesWake:*", "AndroidRuntime:E", "*:S"))
                    .inputStream.bufferedReader().readText()
                val uri = java.net.URI(bridgeUrl)
                val url = "${if (uri.scheme == "https") "wss" else "ws"}://${uri.host}:8791/log"
                val client = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).build()
                client.newWebSocket(
                    Request.Builder().url(url).header("Authorization", "Bearer $key").build(),
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                            webSocket.send(logs)
                            webSocket.close(1000, "done")
                        }
                    },
                )
                Thread.sleep(5_000)
                client.dispatcher.executorService.shutdown()
            }
        }.start()
    }
}
