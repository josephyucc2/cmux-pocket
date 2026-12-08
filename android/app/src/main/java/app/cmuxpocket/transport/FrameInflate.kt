package app.cmuxpocket.transport

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/** Inflates a zlib-compressed UTF-8 payload (gateway "deflate" binary frames). */
fun inflateZlibUtf8(data: ByteArray): String {
    val inflater = Inflater()
    try {
        inflater.setInput(data)
        val out = ByteArrayOutputStream(data.size * 4)
        val buf = ByteArray(8192)
        while (!inflater.finished()) {
            val n = inflater.inflate(buf)
            if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    } finally {
        inflater.end()
    }
}
