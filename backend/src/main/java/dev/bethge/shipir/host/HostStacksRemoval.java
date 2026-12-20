package dev.bethge.shipir.host;

import java.util.UUID;

/**
 * Port implemented by compose/: removes the deployment directories of a host (decrypted {@code .env}, compose files,
 * Git checkouts, staging areas) from disk when the environment is deleted. {@code host/} must not import
 * {@code compose/}, so the call goes through this interface.
 */
public interface HostStacksRemoval {

    /**
     * First step, before the host row (and by cascade its deployments) is deleted: waits (bounded) for runs of the
     * host's deployments to finish and keeps them from starting again until {@link Pending#close()}. Never throws for a
     * run that does not finish in time; that shows up in {@link Pending#removeAfterCommit()}.
     */
    Pending begin(UUID hostId);

    /** The state between {@link #begin} and the end of the deletion; always {@link #close() closed} by the caller. */
    interface Pending extends AutoCloseable {

        /** Does nothing: used when no compose module is present. */
        Pending NONE = new Pending() {
            @Override
            public void removeAfterCommit() {
            }

            @Override
            public void close() {
            }
        };

        /**
         * After the database commit: announces every cascaded deployment as removed, then removes
         * {@code <stacks>/<hostId>} without following links (a symlink is unlinked, its target stays). A missing
         * directory is not an error.
         *
         * @throws RuntimeException if something could not be deleted or a run was still in progress (the directory is
         *                          then left alone)
         */
        void removeAfterCommit();

        @Override
        void close();
    }
}
