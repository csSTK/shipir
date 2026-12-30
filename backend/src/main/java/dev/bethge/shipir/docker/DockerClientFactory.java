package dev.bethge.shipir.docker;

import com.github.dockerjava.api.DockerClient;

/** Creates a docker-java client for an endpoint; a seam so the manager can be tested with fakes. */
interface DockerClientFactory {

    DockerClient create(DockerEndpoint endpoint);

    /**
     * A client for calls with an overall deadline of their own, which may be longer than the read timeout: same
     * endpoint security, but a transport response timeout that does not cut such a call short.
     */
    default DockerClient createForCalls(DockerEndpoint endpoint) {
        return create(endpoint);
    }
}
