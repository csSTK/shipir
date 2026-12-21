-- Container ids for the managed proxy and its routes. Existing rows get NULL.

-- Docker container id of the managed proxy, recorded by Shipir after its own proxy runs.
ALTER TABLE proxy_instances
    ADD COLUMN container_id VARCHAR(64) NULL;

-- Id of the container the route is bound to. container_name stays for display and for legacy name binding.
-- deployment_id is the Shipir deployment that owns the routed container (NULL for standalone containers), used to rebind
-- after Shipir's own recreates. ON DELETE SET NULL: deleting the deployment keeps the route.
ALTER TABLE proxy_routes
    ADD COLUMN container_id VARCHAR(64) NULL,
    ADD COLUMN deployment_id UUID NULL REFERENCES deployments (id) ON DELETE SET NULL;
