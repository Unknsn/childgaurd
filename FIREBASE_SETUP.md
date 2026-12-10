# SafeBand Guardian — Firebase Cloud Backend Setup Guide

SafeBand Guardian now uses **Firebase** (`FirebaseAuth`, `Cloud Firestore`, and `Cloud Functions`) as its primary cloud backend (`firebase://cloud`), eliminating the need to keep a laptop server or Cloudflare Tunnel running.

---

## 1. What Was Already Installed & Configured

- **Firebase CLI**: Installed globally (`firebase-tools` v15.39.0).
- **Firebase Project Config** (`firebase/`):
  - [firebase.json](file:///d:/sip/firebase/firebase.json) — Firestore rules, indexes, Cloud Functions, and local Emulator Suite config.
  - [firestore.rules](file:///d:/sip/firebase/firestore.rules) — Role-based security rules (including open creation on `relay_observations` so bystander emergency relays never fail).
  - [firestore.indexes.json](file:///d:/sip/firebase/firestore.indexes.json) — Composite indexes for location history, incidents, and relay observations.
  - [functions/index.js](file:///d:/sip/firebase/functions/index.js) — Express REST API (`/api/v1/*`) + Firestore triggers (`onIncidentCreated`, `onRelayObservationCreated`).
- **Android Integration**:
  - [FirebaseBackendClient.kt](file:///d:/sip/app/src/main/java/com/example/network/FirebaseBackendClient.kt) — Direct Cloud Firestore & Firebase Auth client.
  - [SafeBandApiClient.kt](file:///d:/sip/app/src/main/java/com/example/network/SafeBandApiClient.kt) — Automatically routes to Firebase when endpoint is `firebase://cloud` (default).
  - [EmergencyRelayManager.kt](file:///d:/sip/app/src/main/java/com/example/service/EmergencyRelayManager.kt) — Uploads bystander relay observations directly to Firestore `relay_observations`.

---

## 2. Final 3 Steps to Connect Your Live Firebase Project

Because authenticating with Google/Firebase requires your personal Google account, complete these steps once:

### Step 1: Log in to Firebase CLI & Select/Create Your Project
```powershell
firebase login
cd firebase
firebase projects:list
# Either link an existing project:
firebase use <YOUR_FIREBASE_PROJECT_ID>
# Or create a new one in Firebase Console (https://console.firebase.google.com) first
```

### Step 2: Enable Services in Firebase Console & Download `google-services.json`
1. Open [Firebase Console](https://console.firebase.google.com) and select your project.
2. **Authentication**: Go to *Build → Authentication → Sign-in method* and enable **Google**.
3. **Cloud Firestore**: Go to *Build → Firestore Database → Create database*.
4. **Android App**:
   - Click *Project Settings → Add app → Android*.
   - Package name: `com.aistudio.safeband.xqmt`
   - Debug SHA-1: `9C:BD:EB:7C:C6:26:AC:0E:3E:89:67:25:9D:16:10:80:FA:1A:7C:D7`
   - Download **`google-services.json`** and place it at:
     `d:\sip\app\google-services.json`

### Step 3: Deploy Firestore Rules, Indexes & Cloud Functions
```powershell
cd d:\sip\firebase
firebase deploy --only firestore
# Optional (requires Blaze plan for Cloud Functions):
firebase deploy --only functions
```

---

## 3. Running Locally with Firebase Emulator (Optional, Offline Testing)
```powershell
cd d:\sip\firebase
firebase emulators:start
```
Emulator UI will be available at `http://localhost:4000`, Cloud Functions at `http://10.0.2.2:5001`, and Firestore at `http://10.0.2.2:8081`.

---

## 4. Verifying in the Android App
1. Rebuild and install the APK (`.\gradlew :app:assembleDebug`) after placing `app/google-services.json`.
2. Open **SafeBand Guardian → Settings → Backend & Cloud Tunnel**.
3. Ensure the endpoint is set to **`firebase://cloud`** (tap **Edit → Use Firebase** if needed).
4. Tap **Test Connection** — status should turn green (`HEALTHY`).
