package dev.bethge.shipir.host;

/**
 * Port for {@code host/}: tells whether a container is one of Shipir's own one-shot helpers (e.g. the vulnerability
 * scanner), whose crashes are not a user's container problem. The role label alone is not trusted: an image can carry
 * any label, so implementations also check the image the container was created from. Without an implementation no
 * container counts as a helper.
 */
public interface HelperContainers {

    boolean isShipirHelper(String role, String image);
}
