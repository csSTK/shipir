# Code map: backend backup

- backend/src/main/java/dev/bethge/shipir/backup/{BackupService,BackupController,BackupException,TarWriter}.java, backend/src/main/java/dev/bethge/shipir/backup/dto/BackupRequest.java: ADMIN POST /api/backup (step-up) writes encrypted tar.gz of DB and stacks on the request thread (no async timeout); format in BackupService Javadoc
- backend/src/test/java/dev/bethge/shipir/backup/{BackupApiTest,BackupStreamingTest,BackupRealServerTest,BackupSnapshotTest,BackupStepUpTest,BackupTestBase}.java: roles, round trip, chunking, real-server long and failing export, step-up
