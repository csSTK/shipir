package dev.bethge.shipir.docker.client;

import com.github.dockerjava.api.DockerClient;
import dev.bethge.shipir.docker.DockerHostConnectionManager;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Makes a mocked manager hand out one client, as shared, call and body client. */
final class DockerClientStubs {

    private DockerClientStubs() {
    }

    static void stubClient(DockerHostConnectionManager manager, DockerClient client) {
        when(manager.client(any(), any())).thenReturn(client);
        DockerHostConnectionManager.CallClient lent = new DockerHostConnectionManager.CallClient() {
            @Override
            public DockerClient client() {
                return client;
            }

            @Override
            public void discard() {
                // nothing to close
            }

            @Override
            public void close() {
                // nothing to return
            }
        };
        when(manager.callClient(any(), any())).thenReturn(lent);
        when(manager.bodyClient(any(), any())).thenReturn(lent);
    }
}
