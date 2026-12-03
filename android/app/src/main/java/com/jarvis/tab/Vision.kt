package com.jarvis.tab

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.util.Base64
import android.util.Log
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * The tablet's eyes. Front camera (back camera as a fallback, e.g. on the emulator):
 *  - ML Kit face detection with tracking ids, ~6 times a second
 *  - a small preview frame + face boxes streamed to the HUD
 *  - per-track identification with FaceId (known person / unknown)
 *  - movement: where a person came from and went to, approaching or leaving
 *  - presence (someone at the panel) and single photos for Claude
 * Frames never leave the tablet except the one photo Claude is asked to look at.
 */
class Vision(private val activity: ComponentActivity, private val faceId: FaceId?, private val listener: Listener) {

    interface Listener {
        /** A new preview frame (small JPEG, base64) with the current tracks. Any thread. */
        fun onFrame(jpegBase64: String, width: Int, height: Int, mirrored: Boolean, tracks: JSONArray)
        /** Somebody new in view. [from]: "left" | "right" | "centre" (as seen on the panel). */
        fun onTrackStarted(track: Track, from: String)
        /** Identity settled for a track: name, or null for a stranger. */
        fun onIdentified(track: Track, name: String?, score: Float)
        /** Track gone. [to]: "left" | "right" | "centre"; [seconds] it was in view. */
        fun onTrackEnded(track: Track, to: String, seconds: Int)
    }

    class Track(val id: Int, val firstSeen: Long) {
        var lastSeen = firstSeen
        var cx = 0.5f; var cy = 0.5f; var w = 0f; var h = 0f      // normalized, mirrored (as drawn)
        var firstCx = 0.5f
        var name: String? = null
        var identified = false           // final decision made
        var bestScore = -1f
        var unknownVotes = 0
        var lastEmbedMs = 0L
        var embedded = false             // big enough to have been compared with the faces she knows at least once
        var motion = "still"             // approaching | leaving | moving left | moving right | still
        private val sizeHistory = ArrayDeque<Pair<Long, Float>>()
        private val xHistory = ArrayDeque<Pair<Long, Float>>()

        fun update(now: Long) {
            lastSeen = now
            sizeHistory.addLast(now to w); xHistory.addLast(now to cx)
            while (sizeHistory.size > 12) sizeHistory.removeFirst()
            while (xHistory.size > 12) xHistory.removeFirst()
            if (sizeHistory.size >= 6) {
                val dw = sizeHistory.last().second - sizeHistory.first().second
                val dx = xHistory.last().second - xHistory.first().second
                motion = when {
                    dw > 0.06f -> "approaching"
                    dw < -0.06f -> "leaving"
                    dx > 0.12f -> "moving right"
                    dx < -0.12f -> "moving left"
                    else -> "still"
                }
            }
        }

        fun label(): String = name ?: if (identified) "UNKNOWN" else "SCANNING"

        fun toJson(): JSONObject = JSONObject().put("id", id).put("x", cx - w / 2).put("y", cy - h / 2)
            .put("w", w).put("h", h).put("name", name ?: JSONObject.NULL).put("label", label())
            .put("known", name != null).put("identified", identified).put("motion", motion)
            .put("score", bestScore.toDouble())
    }

    @Volatile var online = false
        private set
    @Volatile var usingFrontCamera = true
        private set
    @Volatile var faceSinceMs = 0L
        private set
    @Volatile var faceLastMs = 0L
        private set
    val tracks: Map<Int, Track> get() = synchronized(trackMap) { HashMap(trackMap) }

    private val trackMap = HashMap<Int, Track>()
    private val executor = Executors.newSingleThreadExecutor()
    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)   // smile / eyes-open probabilities
            .setMinFaceSize(0.08f)
            .enableTracking()
            .build()
    )
    private var provider: ProcessCameraProvider? = null
    @Volatile private var noCamera = false
    private var lastAnalysisMs = 0L
    private var lastFrameMs = 0L
    @Volatile private var latestUpright: Bitmap? = null
    @Volatile private var photoRequest: ((ByteArray?) -> Unit)? = null
    @Volatile private var enrollRequest: Pair<String, (Int) -> Unit>? = null
    private var enrollCount = 0
    @Volatile var previewEnabled = true

    // How the person at the panel looks, from ML Kit's on-device face classifier, over the last ~8 seconds.
    // Nothing leaves the tablet. happy | smiling | sleepy | tired | focused | restless | looking away | calm | unknown
    @Volatile var look = "unknown"
        private set
    private var lookN = 0
    private var lookLastMs = 0L
    private var smile = 0f; private var eyesShut = 0f; private var eyesOpen = 1f; private var headDown = 0f
    private var turnedAway = 0f; private var fidget = 0f
    private var lastYaw = 0f; private var lastPitch = 0f

    private fun updateLook(f: Face, now: Long) {
        if (now - lookLastMs > 20_000) lookN = 0                         // someone new, or back after a break: start over
        lookLastMs = now
        val a = maxOf(1f / ++lookN, 0.03f)                              // running average, ~8 s at 4.5 frames/s
        fun mix(old: Float, v: Float) = old + a * (v - old)
        f.smilingProbability?.let { smile = mix(smile, it) }
        val l = f.leftEyeOpenProbability; val r = f.rightEyeOpenProbability
        if (l != null && r != null) {
            eyesShut = mix(eyesShut, if (l < 0.2f && r < 0.2f) 1f else 0f)
            eyesOpen = mix(eyesOpen, (l + r) / 2)
        }
        val yaw = f.headEulerAngleY; val pitch = f.headEulerAngleX
        val moved = if (lookN > 1) kotlin.math.abs(yaw - lastYaw) + kotlin.math.abs(pitch - lastPitch) else 0f
        lastYaw = yaw; lastPitch = pitch
        fidget = mix(fidget, if (moved > 9f) 1f else 0f)                // head moving a lot from frame to frame
        headDown = mix(headDown, if (pitch < -12f) 1f else 0f)
        turnedAway = mix(turnedAway, if (kotlin.math.abs(yaw) > 30f) 1f else 0f)
        look = when {
            lookN < 15 -> "unknown"                                      // under ~3 s of face: too early to say
            eyesShut > 0.4f -> "sleepy"
            smile > 0.55f -> "happy"
            smile > 0.28f -> "smiling"
            eyesOpen < 0.5f -> "tired"
            fidget > 0.35f -> "restless"
            turnedAway > 0.6f -> "looking away"
            headDown > 0.5f -> "focused"
            else -> "calm"
        }
    }

    // What the person is doing, from ML Kit's on-device body pose (33 points), checked about twice a second and
    // settled over the last few checks. sitting | standing | walking | lying down | unknown
    @Volatile var posture = "unknown"
        private set
    @Volatile var postureSinceMs = 0L
        private set
    private val poseDetector = PoseDetection.getClient(PoseDetectorOptions.Builder().setDetectorMode(PoseDetectorOptions.STREAM_MODE).build())
    @Volatile private var poseBusy = false
    private var lastPoseMs = 0L
    private val poseVotes = ArrayDeque<String>()
    private val hipTrail = ArrayDeque<Triple<Long, Float, Float>>()       // time, hip x, body height (all in frame fractions)

    private fun checkPose(upright: Bitmap, now: Long) {
        if (poseBusy || now - lastPoseMs < 450) return
        lastPoseMs = now; poseBusy = true
        val scale = minOf(1f, 512f / maxOf(upright.width, upright.height))
        val small = Bitmap.createScaledBitmap(upright, (upright.width * scale).toInt(), (upright.height * scale).toInt(), true)
        poseDetector.process(InputImage.fromBitmap(small, 0))
            .addOnSuccessListener { pose ->
                val w = small.width.toFloat(); val h = small.height.toFloat()
                fun pt(type: Int) = pose.getPoseLandmark(type)?.takeIf { it.inFrameLikelihood > 0.6f }?.position
                val ls = pt(PoseLandmark.LEFT_SHOULDER); val rs = pt(PoseLandmark.RIGHT_SHOULDER)
                val lh = pt(PoseLandmark.LEFT_HIP); val rh = pt(PoseLandmark.RIGHT_HIP)
                val lk = pt(PoseLandmark.LEFT_KNEE); val rk = pt(PoseLandmark.RIGHT_KNEE)
                val la = pt(PoseLandmark.LEFT_ANKLE); val ra = pt(PoseLandmark.RIGHT_ANKLE)
                val nose = pt(PoseLandmark.NOSE)
                val vote: String? = if (ls == null || rs == null) null else {
                    val sx = (ls.x + rs.x) / 2; val sy = (ls.y + rs.y) / 2
                    val hip = if (lh != null && rh != null) PointF((lh.x + rh.x) / 2, (lh.y + rh.y) / 2) else lh ?: rh
                    if (hip == null) {
                        // only the upper body in view (close to the panel): sideways shoulders mean lying, else sitting
                        val shoulderTilt = Math.toDegrees(kotlin.math.atan2(kotlin.math.abs(ls.y - rs.y).toDouble(), kotlin.math.abs(ls.x - rs.x).toDouble()))
                        if (shoulderTilt > 50 || (nose != null && kotlin.math.abs(nose.y - sy) < 0.04f * h && kotlin.math.abs(nose.x - sx) > 0.12f * w)) "lying down" else "sitting"
                    } else {
                        val torso = Math.toDegrees(kotlin.math.atan2(kotlin.math.abs(hip.x - sx).toDouble(), kotlin.math.abs(hip.y - sy).toDouble()))
                        val knee = if (lk != null && rk != null) PointF((lk.x + rk.x) / 2, (lk.y + rk.y) / 2) else lk ?: rk
                        val ankle = if (la != null && ra != null) PointF((la.x + ra.x) / 2, (la.y + ra.y) / 2) else la ?: ra
                        val bodyH = ((ankle?.y ?: knee?.y ?: hip.y) - minOf(sy, nose?.y ?: sy)) / h
                        hipTrail.addLast(Triple(now, hip.x / w, bodyH))
                        while (hipTrail.isNotEmpty() && now - hipTrail.first().first > 2500) hipTrail.removeFirst()
                        val drift = if (hipTrail.size >= 3) hipTrail.maxOf { it.second } - hipTrail.minOf { it.second } else 0f
                        val grow = if (hipTrail.size >= 3) kotlin.math.abs(hipTrail.last().third - hipTrail.first().third) else 0f
                        when {
                            torso > 55 -> "lying down"
                            knee != null && run {
                                val thigh = Math.toDegrees(kotlin.math.atan2(kotlin.math.abs(knee.y - hip.y).toDouble(), kotlin.math.abs(knee.x - hip.x).toDouble()))
                                thigh < 40                                            // thigh close to level: seated
                            } -> "sitting"
                            knee == null -> "sitting"                                 // hips but no knees: behind a desk
                            drift > 0.10f || grow > 0.12f -> "walking"
                            else -> "standing"
                        }
                    }
                }
                synchronized(poseVotes) {
                    poseVotes.addLast(vote ?: "unknown")
                    while (poseVotes.size > 6) poseVotes.removeFirst()
                    val best = poseVotes.groupingBy { it }.eachCount().maxByOrNull { (k, n) -> n + if (k == "walking") 1 else 0 }?.key ?: "unknown"
                    // walking shows up in bursts: two of the last six checks are enough
                    val settled = if ((poseVotes.count { it == "walking" }) >= 2) "walking" else best
                    if (settled != posture) { posture = settled; postureSinceMs = now }
                }
            }
            .addOnCompleteListener { small.recycle(); poseBusy = false }
    }

    @Volatile var previewFps = 5

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        if (noCamera || online) return
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(ResolutionSelector.Builder()
                        .setResolutionStrategy(ResolutionStrategy(Size(1024, 768), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                        .build())
                    .build()
                analysis.setAnalyzer(executor, ::analyze)
                p.unbindAll()
                val front = p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                usingFrontCamera = front
                p.bindToLifecycle(activity, if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                online = true
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "no camera: ${e.message}"); noCamera = true; online = false
            } catch (e: Exception) {
                Log.w(TAG, "camera unavailable", e); online = false
            }
        }, activity.mainExecutor)
    }

    fun stop() {
        provider?.unbindAll()
        posture = "unknown"; look = "unknown"
        online = false
        enrollRequest?.let { e -> enrollRequest = null; e.second(enrollCount) }     // a face being learned ends with the camera
        faceSinceMs = 0
        synchronized(trackMap) { trackMap.clear() }
    }

    /** One JPEG (max 1280 px) of the latest frame, or null if the camera is off. */
    fun takePhoto(callback: (ByteArray?) -> Unit) {
        if (!online) { callback(null); return }
        photoRequest = callback
    }

    /** Learns the largest face in view as [name] over the next few frames; callback gets the number of samples. */
    fun enroll(name: String, callback: (Int) -> Unit) {
        if (faceId == null || !online) { callback(0); return }
        enrollCount = 0
        enrollSince = System.currentTimeMillis()
        enrollRequest = name to callback
    }

    /** Stops a face being learned (the caller gave up waiting): the next face close by isn't learned under that name. */
    fun cancelEnroll() { enrollRequest = null }

    /** When the face being learned was asked for: after 10 s it ends with what it has (it never stays armed). */
    @Volatile private var enrollSince = 0L

    val someoneUnknownInView: Boolean
        get() = synchronized(trackMap) { trackMap.values.any { it.identified && it.name == null } }

    val knownInView: List<String>
        get() = synchronized(trackMap) { trackMap.values.mapNotNull { it.name }.distinct() }

    /** How bright the camera picture is, 0 (black) .. 255, smoothed over a few frames. */
    @Volatile var lightLevel = 128
        private set
    /** Too dark to tell faces apart reliably: an unmatched face may well be the owner. */
    val dark get() = lightLevel < DARK_BELOW
    private var lightAvg = -1.0

    /** Average of the brightness (Y) plane, sampled on a coarse grid (cheap: ~1000 reads). */
    private fun measureLight(media: android.media.Image) = runCatching {
        val p = media.planes[0]; val buf = p.buffer
        val w = media.width; val h = media.height
        var sum = 0L; var n = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) { sum += (buf.get(y * p.rowStride + x * p.pixelStride).toInt() and 0xff); n++; x += w / 32 + 1 }
            y += h / 32 + 1
        }
        if (n > 0) {
            val v = sum.toDouble() / n
            lightAvg = if (lightAvg < 0) v else lightAvg * 0.8 + v * 0.2
            lightLevel = lightAvg.toInt()
        }
    }

    // ---------------------------------------------------------------- analysis

    @OptIn(ExperimentalGetImage::class)
    /** Camera frames analysed since start (the Tab status panel turns this into frames per second). */
    @Volatile var framesAnalysed = 0L
        private set

    private fun analyze(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (now - lastAnalysisMs < 220) { proxy.close(); return }    // ~4.5 detections/s is plenty
        lastAnalysisMs = now
        framesAnalysed++
        val media = proxy.image
        if (media == null) { proxy.close(); return }
        val rotation = proxy.imageInfo.rotationDegrees
        measureLight(media)
        val input = InputImage.fromMediaImage(media, rotation)

        // Upright bitmap for preview, recognition and photos (made once per analysed frame).
        val upright = try {
            val raw = proxy.toBitmap()
            if (rotation != 0) Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
            else raw
        } catch (e: Exception) { null }

        detector.process(input)
            .addOnSuccessListener { faces -> onFaces(faces, upright, now) }
            .addOnFailureListener { Log.w(TAG, "detect failed: ${it.message}") }
            .addOnCompleteListener { proxy.close() }
    }

    private fun onFaces(faces: List<Face>, upright: Bitmap?, now: Long) {
        val fw = upright?.width?.toFloat() ?: 1f
        val fh = upright?.height?.toFloat() ?: 1f
        val mirrored = usingFrontCamera

        // presence
        if (faces.isNotEmpty()) {
            if (faceSinceMs == 0L) faceSinceMs = now
            faceLastMs = now
        } else if (now - faceLastMs > 900) faceSinceMs = 0

        // tracks
        val seen = HashSet<Int>()
        var largest: Face? = null
        synchronized(trackMap) {
            for (f in faces) {
                val id = f.trackingId ?: continue
                seen += id
                val b = f.boundingBox
                var cx = (b.exactCenterX()) / fw
                if (mirrored) cx = 1f - cx
                val t = trackMap[id] ?: Track(id, now).also {
                    it.firstCx = cx
                    trackMap[id] = it
                    listener.onTrackStarted(it, side(cx))
                }
                t.cx = cx; t.cy = b.exactCenterY() / fh; t.w = b.width() / fw; t.h = b.height() / fh
                t.update(now)
                if (largest == null || b.width() > largest!!.boundingBox.width()) largest = f
            }
            largest?.let { updateLook(it, now) }
            val gone = trackMap.values.filter { it.id !in seen && now - it.lastSeen > 1200 }
            for (t in gone) {
                trackMap.remove(t.id)
                listener.onTrackEnded(t, side(t.cx), ((now - t.firstSeen) / 1000).toInt())
            }
        }

        // recognition and enrolment on the upright frame
        if (upright != null && faceId != null) {
            var enroll = enrollRequest
            if (enroll != null && now - enrollSince > 10_000) { enrollRequest = null; enroll.second(enrollCount); enroll = null }
            val big = largest
            // never learn a face she already knows as someone else (the owner standing closer than the new person)
            val bigName = big?.trackingId?.let { id -> synchronized(trackMap) { trackMap[id] } }?.takeIf { it.identified }?.name
            if (enroll != null && big != null && big.boundingBox.width() > 80 && (bigName == null || bigName.equals(enroll.first, ignoreCase = true))) {
                faceId.embed(upright, landmarks(big))?.takeIf { e ->
                    // the face itself, not just its track (a new track id has no name yet): someone else's is never learned
                    faceId.match(e).name.let { it == null || it.equals(enroll.first, ignoreCase = true) }
                }?.let { e ->
                    faceId.enroll(enroll.first, e)
                    enrollCount++
                    synchronized(trackMap) { big.trackingId?.let { trackMap[it] }?.let { it.name = enroll.first; it.identified = true; it.bestScore = 1f } }
                }
                if (enrollCount >= ENROLL_SAMPLES) { enrollRequest = null; enroll.second(enrollCount) }
            } else {
                for (f in faces) {
                    val id = f.trackingId ?: continue
                    val t = synchronized(trackMap) { trackMap[id] } ?: continue
                    // A face judged unknown is looked at again every few seconds: a bad angle or a hand over the
                    // face must not leave the owner labelled a stranger for as long as they stay in view.
                    if (t.name != null || f.boundingBox.width() < 70) continue
                    if (now - t.lastEmbedMs < (if (t.identified) 3000 else 1200)) continue
                    t.lastEmbedMs = now
                    val e = faceId.embed(upright, landmarks(f)) ?: continue
                    val m = faceId.match(e)
                    t.embedded = true
                    if (m.score > t.bestScore) t.bestScore = m.score
                    if (m.name != null) {
                        t.name = m.name; t.identified = true
                        listener.onIdentified(t, m.name, m.score)
                    } else if (!t.identified && (m.score < FaceId.UNKNOWN_BELOW || faceId.names.isEmpty())) {
                        // in a dark room a poor match is often the owner: look many more times before calling it a stranger
                        if (++t.unknownVotes >= (if (dark) 10 else 3)) { t.identified = true; listener.onIdentified(t, null, t.bestScore) }
                    }
                }
            }
        }

        // body pose: sitting / standing / walking / lying (also with no face in view)
        if (upright != null) checkPose(upright, now)
        else if (now - lastPoseMs > 5000) posture = "unknown"

        // photo for Claude
        photoRequest?.let { cb ->
            photoRequest = null
            cb(upright?.let { jpeg(it, 1280, 85) })
        }

        // preview frame for the HUD
        if (upright != null && previewEnabled && now - lastFrameMs >= 1000 / previewFps) {
            lastFrameMs = now
            val small = jpeg(upright, 384, 50)
            val arr = JSONArray()
            val biggest = largest?.trackingId
            synchronized(trackMap) { trackMap.values.filter { now - it.lastSeen < 400 }.forEach { arr.put(it.toJson().put("look", if (it.id == biggest) look else "").put("pose", if (it.id == biggest) posture else "")) } }
            listener.onFrame(Base64.encodeToString(small, Base64.NO_WRAP), upright.width, upright.height, mirrored, arr)
        }
        latestUpright?.let { if (it !== upright) it.recycle() }
        latestUpright = upright
    }

    private fun side(cx: Float) = if (cx < 0.33f) "left" else if (cx > 0.67f) "right" else "centre"

    private fun landmarks(f: Face): List<PointF?> = listOf(
        FaceLandmark.LEFT_EYE, FaceLandmark.RIGHT_EYE, FaceLandmark.NOSE_BASE, FaceLandmark.MOUTH_LEFT, FaceLandmark.MOUTH_RIGHT,
    ).map { f.getLandmark(it)?.position }

    private fun jpeg(bmp: Bitmap, maxSide: Int, quality: Int): ByteArray {
        val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
        val b = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        return ByteArrayOutputStream().use { out -> b.compress(Bitmap.CompressFormat.JPEG, quality, out); out.toByteArray() }
            .also { if (b !== bmp) b.recycle() }
    }

    companion object {
        private const val TAG = "Vision"
        private const val ENROLL_SAMPLES = 5
        const val DARK_BELOW = 55
    }
}
