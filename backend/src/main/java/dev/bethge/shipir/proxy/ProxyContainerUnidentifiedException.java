package dev.bethge.shipir.proxy;

import org.springframework.http.HttpStatus;

/**
 * The managed proxy's container cannot be identified from Shipir's own records (none recorded and none or several
 * mount the config volume, or the volume is not the proxy's). Still a 502 {@code PROXY_SYNC_FAILED}; the type lets the
 * proxy status say so instead of showing nothing. The message carries no host or secret details.
 */
public class ProxyContainerUnidentifiedException extends ProxyException {

    public ProxyContainerUnidentifiedException(String message) {
        super(HttpStatus.BAD_GATEWAY, ProxySyncService.SYNC_FAILED, message);
    }
}
