const { onRequest } = require("firebase-functions/v2/https");
const { onDocumentCreated } = require("firebase-functions/v2/firestore");
const { logger } = require("firebase-functions");
const admin = require("firebase-admin");
const express = require("express");
const cors = require("cors");

admin.initializeApp();
const db = admin.firestore();

const app = express();
app.use(cors({ origin: true }));
app.use(express.json());

// Helper: Extract Firebase Auth UID if Bearer token is provided
async function resolveAuthUid(req) {
  const authHeader = req.headers.authorization || "";
  if (authHeader.startsWith("Bearer ")) {
    const token = authHeader.substring(7).trim();
    if (token) {
      try {
        const decoded = await admin.auth().verifyIdToken(token);
        return decoded.uid;
      } catch (e) {
        logger.debug("Optional token verification skipped or failed:", e.message);
      }
    }
  }
  return null;
}

// 1. Health Check
app.get(["/api/v1/health", "/health"], (req, res) => {
  res.json({
    status: "UP",
    service: "SafeBand Guardian Firebase Backend",
    version: "4.1.0",
    provider: "FIREBASE",
    timestamp: new Date().toISOString()
  });
});

// 2. Google Auth verification & session sync
app.post("/api/v1/auth/google", async (req, res) => {
  try {
    const { idToken } = req.body || {};
    if (!idToken) {
      return res.status(400).json({ error: "idToken is required" });
    }
    const decoded = await admin.auth().verifyIdToken(idToken);
    const uid = decoded.uid;
    const email = decoded.email || `${uid}@safeband.firebase`;
    const displayName = decoded.name || "Parent Guardian";

    await db.collection("users").doc(uid).set({
      id: uid,
      email,
      displayName,
      role: "PARENT",
      lastLoginAt: admin.firestore.FieldValue.serverTimestamp()
    }, { merge: true });

    res.json({
      accessToken: idToken,
      refreshToken: idToken,
      user: {
        id: uid,
        email,
        displayName,
        role: "PARENT"
      }
    });
  } catch (e) {
    logger.error("Google auth failed:", e);
    res.status(401).json({ error: "Invalid Firebase/Google ID token" });
  }
});

// 3. Child Profiles
app.post("/api/v1/children", async (req, res) => {
  try {
    const uid = (await resolveAuthUid(req)) || req.body.parentId || "PARENT-FIREBASE";
    const data = req.body || {};
    const docRef = db.collection("children").doc();
    const child = {
      id: docRef.id,
      parentId: uid,
      childName: data.childName || "Child",
      age: data.age || "",
      bloodType: data.bloodType || "O+",
      primaryParentPhone: data.primaryParentPhone || "",
      medicalNotes: data.medicalNotes || "",
      allergies: data.allergies || "",
      pairedDeviceId: data.pairedDeviceId || "",
      createdAt: new Date().toISOString()
    };
    await docRef.set(child);
    res.json(child);
  } catch (e) {
    logger.error("Create child failed:", e);
    res.status(500).json({ error: e.message });
  }
});

app.get("/api/v1/children", async (req, res) => {
  try {
    const uid = await resolveAuthUid(req);
    let query = db.collection("children");
    if (uid) {
      query = query.where("parentId", "==", uid);
    }
    const snap = await query.limit(50).get();
    res.json(snap.docs.map((d) => d.data()));
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

// 4. Child 1-Minute Location Upload & Latest Retrieval
app.post(["/api/v1/locations", "/api/v1/locations/batch"], async (req, res) => {
  try {
    const items = Array.isArray(req.body.locations) ? req.body.locations : [req.body];
    const results = [];
    for (const loc of items) {
      if (!loc || !loc.childId) continue;
      const fixTimestamp = loc.fixTimestamp || new Date().toISOString();
      const docRef = db.collection("locations").doc();
      const record = {
        id: docRef.id,
        childId: loc.childId,
        deviceId: loc.deviceId || "UNKNOWN",
        latitude: Number(loc.latitude),
        longitude: Number(loc.longitude),
        accuracyMeters: loc.accuracyMeters != null ? Number(loc.accuracyMeters) : 10.0,
        sequenceNumber: Number(loc.sequenceNumber || 0),
        fixTimestamp,
        uploadTimestamp: new Date().toISOString(),
        provider: loc.provider || "GPS",
        batteryPercentage: loc.batteryPercentage != null ? Number(loc.batteryPercentage) : null,
        networkStatus: loc.networkStatus || "CELLULAR",
        locationQuality: loc.locationQuality || "GOOD"
      };
      await docRef.set(record);
      await db.collection("children").doc(loc.childId).set({
        id: loc.childId,
        latestLocation: record,
        updatedAt: new Date().toISOString()
      }, { merge: true });
      results.push(record);
    }
    res.json(results.length === 1 ? results[0] : results);
  } catch (e) {
    logger.error("Location upload failed:", e);
    res.status(500).json({ error: e.message });
  }
});

app.get("/api/v1/locations/children/:childId/latest", async (req, res) => {
  try {
    const { childId } = req.params;
    const childDoc = await db.collection("children").doc(childId).get();
    if (childDoc.exists && childDoc.data().latestLocation) {
      return res.json(childDoc.data().latestLocation);
    }
    const snap = await db.collection("locations")
      .where("childId", "==", childId)
      .orderBy("fixTimestamp", "desc")
      .limit(1)
      .get();
    if (snap.empty) {
      return res.status(204).send();
    }
    res.json(snap.docs[0].data());
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

// 5. Geofence Zones & Exits
app.post("/api/v1/geofences", async (req, res) => {
  try {
    const data = req.body || {};
    const docRef = db.collection("geofences").doc();
    const zone = {
      id: docRef.id,
      childId: data.childId || "CHLD-LOCAL",
      name: data.name || "Safe Zone",
      latitude: Number(data.latitude),
      longitude: Number(data.longitude),
      radiusMeters: Number(data.radiusMeters || 150),
      createdAt: new Date().toISOString()
    };
    await docRef.set(zone);
    res.json(zone);
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

app.post("/api/v1/geofences/incidents/exit", async (req, res) => {
  try {
    const data = req.body || {};
    const docRef = db.collection("incidents").doc(`INC-GEO-${Date.now()}`);
    const incident = {
      incidentId: docRef.id,
      childId: data.childId || "CHLD-LOCAL",
      zoneId: data.zoneId || "",
      incidentType: "GEOFENCE_EXIT",
      riskLevel: "HIGH",
      status: "ACTIVE",
      latitude: data.latitude != null ? Number(data.latitude) : null,
      longitude: data.longitude != null ? Number(data.longitude) : null,
      accuracyMeters: data.accuracyMeters != null ? Number(data.accuracyMeters) : null,
      startTimestamp: data.fixTimestamp || new Date().toISOString()
    };
    await docRef.set(incident);
    res.json(incident);
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

// 6. Emergency Incidents (SOS / TAMPER)
app.post("/api/v1/incidents", async (req, res) => {
  try {
    const data = req.body || {};
    const docRef = db.collection("incidents").doc(`INC-${Date.now()}`);
    const incident = {
      incidentId: docRef.id,
      childId: data.childId || "CHLD-LOCAL",
      deviceId: data.deviceId || "ESP32-BAND",
      incidentType: data.incidentType || "MANUAL_SOS",
      riskLevel: data.riskLevel || "CRITICAL",
      source: data.source || "CHILD_APP",
      status: "ACTIVE",
      latitude: data.latitude != null ? Number(data.latitude) : null,
      longitude: data.longitude != null ? Number(data.longitude) : null,
      accuracyMeters: data.accuracyMeters != null ? Number(data.accuracyMeters) : null,
      addressText: data.addressText || null,
      startTimestamp: data.startTimestamp || new Date().toISOString()
    };
    await docRef.set(incident);
    res.json(incident);
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

// 7. Public Bystander Emergency Relay (Zero Child PII, No Auth Required)
app.post(["/api/v1/relay/observations", "/api/relay/alert"], async (req, res) => {
  try {
    const data = req.body || {};
    const docRef = db.collection("relay_observations").doc(`RELAY-${Date.now()}`);
    const obs = {
      observationId: docRef.id,
      incidentId: data.incidentId || data.broadcastId || data.deviceId || "INC-OBSERVATION",
      relayDeviceId: data.relayDeviceId || "RELAY-BYSTANDER",
      alertType: data.alertType || "SOS",
      latitude: Number(data.latitude ?? data.relayLatitude ?? 0.0),
      longitude: Number(data.longitude ?? data.relayLongitude ?? 0.0),
      accuracyMeters: data.accuracyMeters ?? data.accuracy ?? null,
      rssi: data.rssi ?? null,
      hopCount: Number(data.hopCount || 1),
      observedAt: data.observedAt || new Date().toISOString(),
      uploadedAt: new Date().toISOString()
    };
    await docRef.set(obs);
    res.json(obs);
  } catch (e) {
    logger.error("Relay observation upload failed:", e);
    res.status(500).json({ error: e.message });
  }
});

app.get("/api/v1/relay/observations/:incidentId", async (req, res) => {
  try {
    const snap = await db.collection("relay_observations")
      .where("incidentId", "==", req.params.incidentId)
      .orderBy("observedAt", "desc")
      .limit(50)
      .get();
    res.json(snap.docs.map((d) => d.data()));
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

// 8. Pairing Sessions
app.post("/api/v1/pairing/sessions", async (req, res) => {
  try {
    const data = req.body || {};
    const docRef = db.collection("pairing_sessions").doc();
    const session = {
      sessionId: docRef.id,
      childId: data.childId,
      deviceId: data.deviceId,
      status: "PENDING",
      createdAt: new Date().toISOString()
    };
    await docRef.set(session);
    res.json(session);
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

app.post("/api/v1/pairing/:sessionId/complete", async (req, res) => {
  try {
    const { sessionId } = req.params;
    const update = {
      status: "COMPLETED",
      challengeResponse: (req.body && req.body.challengeResponse) || "",
      completedAt: new Date().toISOString()
    };
    await db.collection("pairing_sessions").doc(sessionId).set(update, { merge: true });
    res.json({ sessionId, ...update });
  } catch (e) {
    res.status(500).json({ error: e.message });
  }
});

exports.api = onRequest({ cors: true }, app);

// Firestore Trigger: Log & alert on new emergency incidents
exports.onIncidentCreated = onDocumentCreated("incidents/{incidentId}", async (event) => {
  const data = event.data ? event.data.data() : null;
  if (!data) return;
  logger.warn(`[EMERGENCY INCIDENT] ${data.incidentType} (${data.riskLevel}) for child=${data.childId} at (${data.latitude}, ${data.longitude})`);
});

// Firestore Trigger: Log bystander relay observation
exports.onRelayObservationCreated = onDocumentCreated("relay_observations/{observationId}", async (event) => {
  const data = event.data ? event.data.data() : null;
  if (!data) return;
  logger.info(`[COMMUNITY RELAY] Observation ${data.observationId} for incident=${data.incidentId} from relay=${data.relayDeviceId}`);
});
