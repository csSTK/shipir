# Code map: backend backup

- backend/src/main/java/dev/bethge/shipir/backup/{BackupService,BackupController,BackupException,TarWriter}.java: ADMIN POST /api/backup, encrypted tar.gz; skipped files in manifest
- backend/src/main/java/dev/bethge/shipir/backup/dto/BackupRequest.java: request body (passphrase, step-up)
- backend/src/test/java/dev/bethge/shipir/backup/{BackupApiTest,BackupStreamingTest,BackupSkippedFilesTest,BackupRealServerTest,BackupSnapshotTest,BackupStepUpTest,BackupTestBase}.java: roles, round trip, chunking, skipped stacks files, real-server long and failing export, step-up
