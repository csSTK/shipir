# Code map: backend backup

- backend/src/main/java/dev/bethge/shipir/backup/{BackupService,BackupController,BackupException}.java: ADMIN POST /api/backup, encrypted tar.gz; skipped files in manifest
- backend/src/main/java/dev/bethge/shipir/backup/TarWriter.java: streaming ustar writer; PAX records for names over 100 bytes and sizes from 8 GiB; mtime clamped to the field range
- backend/src/main/java/dev/bethge/shipir/backup/dto/BackupRequest.java: request body (passphrase, step-up)
- backend/src/test/java/dev/bethge/shipir/backup/{BackupApiTest,BackupStreamingTest,BackupSkippedFilesTest,BackupRealServerTest,BackupSnapshotTest,BackupStepUpTest,BackupTestBase,TarWriterTest}.java: roles, round trip, chunking, skipped stacks files, real-server long and failing export, step-up, tar entries of 8 GiB, clamped mtimes
