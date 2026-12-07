# EVE App Handoff (Authoritative Base = `android/` & `backend/`)
- **Branch**: `main` — **Mission C1** (Announcements Runtime DDL & Dead Code Cleanup) on `df64e567`.
- **Last Green Build**: CI [run 47794315245](https://github.com/vishu762701/eve-app/actions/runs/47794315245) (`Eve-debug-apk` `72,921,095` B).
- **Worker Deployed**: [run 47755432425](https://github.com/vishu762701/eve-app/actions/runs/47755432425) (D1 `0001`–`0050` applied; **redeploy recommended** via `deploy-worker.yml` for `backend/src/routes/rooms.ts` change in `b0bf540a`).
- **Mission C1**: Cut `rooms.ts` mute `CREATE TABLE` + added mute/unmute test (`b0bf540a`), removed dead
  `DialogsActivity` `storyHint` (`4b9a650f`), fixed `ChatActivity` hook indents (`df64e567`), audited 16 remaining `backend/src` DDLs.
- **Next for Owner**: Deploy Worker (`deploy-worker.yml`), install `Eve-debug-apk`, verify Announcements/Story-Hint on phone.
