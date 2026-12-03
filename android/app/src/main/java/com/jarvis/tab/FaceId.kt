package com.jarvis.tab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import org.json.JSONArray
import org.json.JSONObject
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * Who is this? ArcFace-style face embeddings (InsightFace MobileFaceNet, "w600k_mbf")
 * on ONNX Runtime. A face is aligned from its 5 landmarks (eyes, nose, mouth corners)
 * to the standard 112x112 template, embedded into 512 numbers, and compared with
 * the enrolled people by cosine similarity. Everything stays on the tablet.
 */
class FaceId(private val context: Context, private val store: Settings) {

    class Person(val name: String, val embeddings: MutableList<FloatArray>)
    data class Match(val name: String?, val score: Float)

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession = context.assets.open("faceid/w600k_mbf.onnx").use {
        env.createSession(it.readBytes(), OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2); setInterOpNumThreads(1)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            addConfigEntry("session.inter_op.allow_spinning", "0")
        })
    }
    private val inputName = session.inputNames.first()
    private val people = ArrayList<Person>()

    init { load() }

    val names: List<String> get() = synchronized(people) { people.map { it.name } }

    // ---------------------------------------------------------------- embedding

    /**
     * Landmarks in upright-frame pixels: left eye, right eye, nose, mouth left, mouth right.
     * Returns null when a landmark is missing.
     */
    fun embed(frame: Bitmap, landmarks: List<PointF?>): FloatArray? {
        if (landmarks.size != 5 || landmarks.any { it == null }) return null
        val aligned = align(frame, landmarks.map { it!! }) ?: return null
        val px = IntArray(112 * 112)
        aligned.getPixels(px, 0, 112, 0, 0, 112, 112)
        aligned.recycle()
        // NCHW, RGB, (x - 127.5) / 127.5
        val data = FloatArray(3 * 112 * 112)
        for (i in px.indices) {
            val c = px[i]
            data[i] = (((c shr 16) and 0xFF) - 127.5f) / 127.5f
            data[112 * 112 + i] = (((c shr 8) and 0xFF) - 127.5f) / 127.5f
            data[2 * 112 * 112 + i] = ((c and 0xFF) - 127.5f) / 127.5f
        }
        val raw = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, 112, 112)).use { t ->
            session.run(mapOf(inputName to t)).use { r ->
                @Suppress("UNCHECKED_CAST")
                (r[0].value as Array<FloatArray>)[0]
            }
        }
        return normalize(raw)
    }

    /** Similarity transform (scale + rotation + shift) from the 5 landmarks to the ArcFace template. */
    private fun align(frame: Bitmap, src: List<PointF>): Bitmap? {
        // Least squares for u = a*x - b*y + tx, v = b*x + a*y + ty (normal equations, 4 unknowns).
        val m = Array(4) { DoubleArray(4) }
        val rhs = DoubleArray(4)
        for (i in 0 until 5) {
            val x = src[i].x.toDouble(); val y = src[i].y.toDouble()
            val u = TEMPLATE[i][0]; val v = TEMPLATE[i][1]
            val rows = arrayOf(doubleArrayOf(x, -y, 1.0, 0.0) to u, doubleArrayOf(y, x, 0.0, 1.0) to v)
            for ((row, target) in rows) {
                for (r in 0 until 4) {
                    rhs[r] += row[r] * target
                    for (c in 0 until 4) m[r][c] += row[r] * row[c]
                }
            }
        }
        val sol = solve4(m, rhs) ?: return null
        val a = sol[0].toFloat(); val b = sol[1].toFloat(); val tx = sol[2].toFloat(); val ty = sol[3].toFloat()
        if (a.isNaN() || b.isNaN()) return null
        val matrix = Matrix().apply { setValues(floatArrayOf(a, -b, tx, b, a, ty, 0f, 0f, 1f)) }
        val out = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(frame, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** Gaussian elimination with partial pivoting for the 4x4 normal equations. */
    private fun solve4(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = 4
        val m = Array(n) { i -> DoubleArray(n + 1) { j -> if (j < n) a[i][j] else b[i] } }
        for (col in 0 until n) {
            var pivot = col
            for (r in col + 1 until n) if (kotlin.math.abs(m[r][col]) > kotlin.math.abs(m[pivot][col])) pivot = r
            if (kotlin.math.abs(m[pivot][col]) < 1e-9) return null
            val tmp = m[col]; m[col] = m[pivot]; m[pivot] = tmp
            for (r in 0 until n) {
                if (r == col) continue
                val f = m[r][col] / m[col][col]
                for (c in col..n) m[r][c] -= f * m[col][c]
            }
        }
        return DoubleArray(n) { m[it][n] / m[it][it] }
    }

    private fun normalize(v: FloatArray): FloatArray {
        var sum = 0f
        for (x in v) sum += x * x
        val inv = 1f / (sqrt(sum) + 1e-6f)
        return FloatArray(v.size) { v[it] * inv }
    }

    // ---------------------------------------------------------------- people

    fun match(embedding: FloatArray): Match {
        var bestName: String? = null
        var best = -1f
        synchronized(people) {
            for (p in people) for (e in p.embeddings) {
                var dot = 0f
                for (i in e.indices) dot += e[i] * embedding[i]
                if (dot > best) { best = dot; bestName = p.name }
            }
        }
        return Match(if (best >= KNOWN_THRESHOLD) bestName else null, best)
    }

    fun enroll(name: String, embedding: FloatArray) {
        synchronized(people) {
            val p = people.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: Person(name.trim(), ArrayList()).also { people += it }
            p.embeddings += embedding
            while (p.embeddings.size > MAX_PER_PERSON) p.embeddings.removeAt(0)
        }
        save()
    }

    fun forget(name: String): Boolean {
        val removed = synchronized(people) { people.removeAll { it.name.equals(name, ignoreCase = true) } }
        if (removed) save()
        return removed
    }

    private fun load() {
        val arr = JSONArray(store.facesJson.ifBlank { "[]" })
        synchronized(people) {
            people.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val embs = o.getJSONArray("e")
                val list = ArrayList<FloatArray>()
                for (j in 0 until embs.length()) {
                    val e = embs.getJSONArray(j)
                    list += FloatArray(e.length()) { e.getDouble(it).toFloat() }
                }
                people += Person(o.getString("name"), list)
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        synchronized(people) {
            for (p in people) {
                val embs = JSONArray()
                for (e in p.embeddings) {
                    val je = JSONArray()
                    for (x in e) je.put(x.toDouble())
                    embs.put(je)
                }
                arr.put(JSONObject().put("name", p.name).put("e", embs))
            }
        }
        store.facesJson = arr.toString()
    }

    companion object {
        const val KNOWN_THRESHOLD = 0.42f      // cosine similarity: confident match
        const val UNKNOWN_BELOW = 0.30f        // clearly somebody else
        private const val MAX_PER_PERSON = 8
        private val TEMPLATE = arrayOf(
            doubleArrayOf(38.2946, 51.6963), doubleArrayOf(73.5318, 51.5014), doubleArrayOf(56.0252, 71.7366),
            doubleArrayOf(41.5493, 92.3655), doubleArrayOf(70.7299, 92.2041),
        )
    }
}
