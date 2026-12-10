@echo off
title SafeBand Guardian - Firebase Local Emulator
cd /d "%~dp0firebase"
echo Starting Firebase Local Emulator Suite (Auth: 9099, Firestore: 8081, Functions: 5001, UI: 4000)...
firebase emulators:start --project safeband-guardian-402
pause
