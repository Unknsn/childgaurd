package com.example.network

import android.util.Log
import com.example.core.device.ProvisioningResult
import com.example.data.local.PairedChild
import com.example.data.local.ProvisioningChallengeEntity
import com.example.data.preferences.SafeBandPreferences
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * FirebaseBackendClient
 *
 * Direct Cloud Firestore + Firebase Auth backend client for SafeBand Guardian.
 * Eliminates the need for a laptop server or Cloudflare tunnel when google-services.json
 * is configured, while remaining 100% safe in unit tests when FirebaseApp is not initialized.
 */
class FirebaseBackendClient(
    private val preferences: SafeBandPreferences
) {
    companion object {
        private const val TAG = "FirebaseBackendClient"
        const val FIREBASE_MODE_URL = "firebase://cloud"
        const val FIREBASE_EMULATOR_URL = "firebase://emulator"
        @Volatile
        private var emulatorConfiguredHost: String? = null
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { e ->
            if (cont.isActive) cont.resumeWithException(e)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }

    fun isAvailable(): Boolean {
        return try {
            FirebaseApp.getInstance()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun configureEmulatorIfNeeded(db: FirebaseFirestore?, auth: FirebaseAuth?) {
        val url = preferences.getBackendBaseUrlDirect().trim()
        if (!url.startsWith("firebase://emulator", ignoreCase = true)) return
        val host = url.removePrefix("firebase://emulator").removePrefix(":").trim().ifEmpty { "10.0.2.2" }
        if (emulatorConfiguredHost == host) return
        synchronized(this) {
            if (emulatorConfiguredHost == host) return
            try {
                db?.useEmulator(host, 8081)
                auth?.useEmulator(host, 9099)
                emulatorConfiguredHost = host
                Log.i(TAG, "Configured Firebase Emulator at $host (Firestore:8081, Auth:9099)")
            } catch (e: IllegalStateException) {
                // Already started/configured; safe to ignore
                emulatorConfiguredHost = host
            }
        }
    }

    private fun firestoreOrNull(): FirebaseFirestore? {
        return try {
            FirebaseApp.getInstance()
            val db = FirebaseFirestore.getInstance()
            configureEmulatorIfNeeded(db, null)
            db
        } catch (_: Exception) {
            null
        }
    }

    private fun authOrNull(): FirebaseAuth? {
        return try {
            FirebaseApp.getInstance()
            val auth = FirebaseAuth.getInstance()
            configureEmulatorIfNeeded(null, auth)
            auth
        } catch (_: Exception) {
            null
        }
    }

    suspend fun checkHealth(): Result<BackendHealthStatus> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(
                IllegalStateException("Firebase not initialized. Add app/google-services.json to enable Firebase Cloud.")
            )
        val start = System.currentTimeMillis()
        try {
            db.collection("_health").document("ping").get(Source.SERVER).awaitResult()
            val latency = System.currentTimeMillis() - start
            Result.success(
                BackendHealthStatus(
                    status = "UP (Firebase)",
                    version = "4.1.0-firebase",
                    latencyMs = latency
                )
            )
        } catch (e: Exception) {
            // Even if _health/ping doesn't exist or permission denied, reaching Firestore server means network is live
            val latency = System.currentTimeMillis() - start
            val msg = e.message.orEmpty()
            if (msg.contains("PERMISSION_DENIED", ignoreCase = true) || msg.contains("NOT_FOUND", ignoreCase = true)) {
                Result.success(
                    BackendHealthStatus(
                        status = "UP (Firebase)",
                        version = "4.1.0-firebase",
                        latencyMs = latency
                    )
                )
            } else {
                Log.w(TAG, "Firebase health check failed: ${e.message}")
                Result.failure(e)
            }
        }
    }

    suspend fun authenticateWithGoogle(idToken: String): Result<BackendAuthResult> = withContext(Dispatchers.IO) {
        val auth = authOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseAuth not initialized"))
        val db = firestoreOrNull()
        try {
            val credential = GoogleAuthProvider.getCredential(idToken, null)
            val authResult = auth.signInWithCredential(credential).awaitResult()
            val firebaseUser = authResult.user
                ?: return@withContext Result.failure(IllegalStateException("Firebase user null after sign-in"))
            val tokenResult = firebaseUser.getIdToken(false).awaitResult()
            val jwt = tokenResult.token ?: idToken
            val email = firebaseUser.email ?: "${firebaseUser.uid}@safeband.firebase"
            val displayName = firebaseUser.displayName

            db?.collection("users")?.document(firebaseUser.uid)?.set(
                mapOf(
                    "id" to firebaseUser.uid,
                    "email" to email,
                    "displayName" to (displayName ?: "Parent Guardian"),
                    "role" to "PARENT",
                    "lastLoginAt" to Instant.now().toString()
                ),
                SetOptions.merge()
            )?.awaitResult()

            preferences.setBackendTokens(jwt, jwt)

            Result.success(
                BackendAuthResult(
                    accessToken = jwt,
                    refreshToken = jwt,
                    userId = firebaseUser.uid,
                    email = email,
                    displayName = displayName,
                    role = "PARENT"
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Firebase Google sign-in failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun createChildProfile(
        childName: String,
        age: String?,
        bloodType: String?,
        phone: String?,
        medicalNotes: String?,
        allergies: String?,
        pairedDeviceId: String?
    ): Result<String> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val docRef = db.collection("children").document()
            val parentId = authOrNull()?.currentUser?.uid ?: "PARENT-FIREBASE"
            val payload = hashMapOf(
                "id" to docRef.id,
                "parentId" to parentId,
                "childName" to childName,
                "age" to (age ?: ""),
                "bloodType" to (bloodType ?: "O+"),
                "primaryParentPhone" to (phone ?: ""),
                "medicalNotes" to (medicalNotes ?: ""),
                "allergies" to (allergies ?: ""),
                "pairedDeviceId" to (pairedDeviceId ?: ""),
                "createdAt" to Instant.now().toString()
            )
            docRef.set(payload).awaitResult()
            Result.success(docRef.id)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create child profile in Firestore: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun listChildren(): Result<List<JSONObject>> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val parentId = authOrNull()?.currentUser?.uid
            val query = if (parentId != null) {
                db.collection("children").whereEqualTo("parentId", parentId)
            } else {
                db.collection("children").limit(50)
            }
            val snap = query.get().awaitResult()
            val list = snap.documents.map { doc ->
                JSONObject(doc.data ?: emptyMap<String, Any>())
            }
            Result.success(list)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun uploadLocation(
        childId: String,
        deviceId: String,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Float,
        seq: Long,
        batteryPct: Int
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val nowIso = Instant.now().toString()
            val docRef = db.collection("locations").document()
            val record = hashMapOf(
                "id" to docRef.id,
                "childId" to childId,
                "deviceId" to deviceId,
                "latitude" to latitude,
                "longitude" to longitude,
                "accuracyMeters" to accuracyMeters.toDouble(),
                "sequenceNumber" to seq,
                "fixTimestamp" to nowIso,
                "uploadTimestamp" to nowIso,
                "provider" to "GPS",
                "batteryPercentage" to batteryPct,
                "networkStatus" to "CLOUD_FIREBASE",
                "locationQuality" to "GOOD"
            )
            docRef.set(record).awaitResult()
            db.collection("children").document(childId).set(
                mapOf(
                    "id" to childId,
                    "latestLocation" to record,
                    "updatedAt" to nowIso
                ),
                SetOptions.merge()
            ).awaitResult()
            Result.success(true)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to upload location to Firestore: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun getLatestChildLocation(childId: String): Result<JSONObject?> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val childSnap = db.collection("children").document(childId).get().awaitResult()
            val latestMap = childSnap.get("latestLocation") as? Map<*, *>
            if (latestMap != null) {
                return@withContext Result.success(JSONObject(latestMap))
            }
            val querySnap = db.collection("locations")
                .whereEqualTo("childId", childId)
                .orderBy("fixTimestamp", Query.Direction.DESCENDING)
                .limit(1)
                .get()
                .awaitResult()
            if (querySnap.isEmpty) {
                Result.success(null)
            } else {
                Result.success(JSONObject(querySnap.documents.first().data ?: emptyMap<String, Any>()))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun createGeofenceZone(
        childId: String,
        name: String,
        latitude: Double,
        longitude: Double,
        radiusMeters: Float
    ): Result<String> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val docRef = db.collection("geofences").document()
            val payload = hashMapOf(
                "id" to docRef.id,
                "childId" to childId,
                "name" to name,
                "latitude" to latitude,
                "longitude" to longitude,
                "radiusMeters" to radiusMeters.toDouble(),
                "createdAt" to Instant.now().toString()
            )
            docRef.set(payload).awaitResult()
            Result.success(docRef.id)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun reportGeofenceExit(
        childId: String,
        zoneId: String,
        lat: Double,
        lon: Double,
        acc: Float
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val incidentId = "INC-GEO-${System.currentTimeMillis()}"
            val payload = hashMapOf(
                "incidentId" to incidentId,
                "childId" to childId,
                "zoneId" to zoneId,
                "incidentType" to "GEOFENCE_EXIT",
                "riskLevel" to "HIGH",
                "status" to "ACTIVE",
                "latitude" to lat,
                "longitude" to lon,
                "accuracyMeters" to acc.toDouble(),
                "startTimestamp" to Instant.now().toString()
            )
            db.collection("incidents").document(incidentId).set(payload).awaitResult()
            Result.success(true)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun reportEmergencyIncident(
        childId: String,
        deviceId: String,
        incidentType: String,
        riskLevel: String = "CRITICAL",
        lat: Double? = null,
        lon: Double? = null,
        acc: Float? = null,
        addressText: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val incidentId = "INC-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(4)}"
            val payload = hashMapOf<String, Any?>(
                "incidentId" to incidentId,
                "childId" to childId,
                "deviceId" to deviceId,
                "incidentType" to incidentType,
                "riskLevel" to riskLevel,
                "source" to if (incidentType == "TAMPER") "ESP32_BLE" else "CHILD_APP",
                "status" to "ACTIVE",
                "latitude" to lat,
                "longitude" to lon,
                "accuracyMeters" to acc?.toDouble(),
                "addressText" to addressText,
                "startTimestamp" to Instant.now().toString()
            )
            db.collection("incidents").document(incidentId).set(payload).awaitResult()
            Result.success(incidentId)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun uploadRelayObservation(
        incidentId: String,
        relayDeviceId: String,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Float,
        rssi: Int,
        hopCount: Int = 1
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val observationId = "RELAY-${UUID.randomUUID().toString().take(8)}"
            val nowIso = Instant.now().toString()
            val payload = hashMapOf<String, Any?>(
                "observationId" to observationId,
                "incidentId" to incidentId,
                "relayDeviceId" to relayDeviceId,
                "latitude" to latitude,
                "longitude" to longitude,
                "accuracyMeters" to accuracyMeters.toDouble(),
                "rssi" to rssi,
                "hopCount" to hopCount,
                "observedAt" to nowIso,
                "uploadedAt" to nowIso
            )
            db.collection("relay_observations").document(observationId).set(payload).awaitResult()
            Result.success(true)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun createPairingSession(childId: String, deviceId: String): Result<JSONObject> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val docRef = db.collection("pairing_sessions").document()
            val session = hashMapOf(
                "sessionId" to docRef.id,
                "childId" to childId,
                "deviceId" to deviceId,
                "status" to "PENDING",
                "createdAt" to Instant.now().toString()
            )
            docRef.set(session).awaitResult()
            Result.success(JSONObject(session))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun completePairingSession(sessionId: String, challengeResponse: String): Result<JSONObject> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val update = hashMapOf(
                "sessionId" to sessionId,
                "status" to "COMPLETED",
                "challengeResponse" to challengeResponse,
                "completedAt" to Instant.now().toString()
            )
            db.collection("pairing_sessions").document(sessionId).set(update, SetOptions.merge()).awaitResult()
            Result.success(JSONObject(update))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun publishPairingChallenge(challenge: ProvisioningChallengeEntity): Result<Boolean> = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext Result.failure(IllegalStateException("FirebaseFirestore not initialized"))
        try {
            val payload = hashMapOf(
                "challengeId" to challenge.challengeId,
                "childDeviceId" to challenge.childDeviceId,
                "oneTimeCode" to challenge.oneTimeCode,
                "expiresAt" to challenge.expiresAt,
                "status" to challenge.status,
                "parentUserId" to challenge.parentUserId,
                "createdAt" to Instant.now().toString()
            )
            db.collection("pairing_sessions").document(challenge.oneTimeCode).set(payload).awaitResult()
            Result.success(true)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to publish pairing challenge to Firestore: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun claimRemotePairingChallenge(code: String, childName: String): ProvisioningResult = withContext(Dispatchers.IO) {
        val db = firestoreOrNull()
            ?: return@withContext ProvisioningResult.InvalidCode("Invalid pairing code (offline)")
        val cleanCode = code.trim().filter { it.isDigit() }
        if (cleanCode.length != 6) {
            return@withContext ProvisioningResult.InvalidCode("Pairing code must be 6 digits")
        }
        return@withContext try {
            val docRef = db.collection("pairing_sessions").document(cleanCode)
            val snap = docRef.get().awaitResult()
            if (!snap.exists()) {
                return@withContext ProvisioningResult.InvalidCode("Invalid pairing code")
            }
            val status = snap.getString("status") ?: "PENDING"
            val expiresAt = snap.getLong("expiresAt") ?: 0L
            val childDeviceId = snap.getString("childDeviceId") ?: "EP-$cleanCode"
            val parentUserId = snap.getString("parentUserId") ?: "PARENT-FIREBASE"
            val now = System.currentTimeMillis()
            if (expiresAt < now) {
                docRef.set(mapOf("status" to "EXPIRED"), SetOptions.merge()).awaitResult()
                return@withContext ProvisioningResult.Expired("Challenge code has expired")
            }
            if (status != "PENDING") {
                return@withContext ProvisioningResult.InvalidCode("Pairing code has already been used")
            }

            docRef.set(
                mapOf(
                    "status" to "CLAIMED",
                    "claimedAt" to now,
                    "childName" to childName
                ),
                SetOptions.merge()
            ).awaitResult()

            db.collection("children").document(childDeviceId).set(
                mapOf(
                    "id" to childDeviceId,
                    "parentId" to parentUserId,
                    "childName" to childName,
                    "pairedDeviceId" to childDeviceId,
                    "status" to "PAIRED",
                    "updatedAt" to Instant.now().toString()
                ),
                SetOptions.merge()
            ).awaitResult()

            val pairedChild = PairedChild(
                deviceId = childDeviceId,
                childName = childName,
                age = "8",
                bloodType = "O+",
                primaryGuardianPhone = "+91 98765 43210",
                isPhysicalEsp32 = childDeviceId.startsWith("EP-") || childDeviceId.startsWith("T2")
            )
            ProvisioningResult.Success(pairedChild)
        } catch (e: Exception) {
            Log.e(TAG, "Remote pairing claim failed: ${e.message}")
            ProvisioningResult.Error(e)
        }
    }
}
