package dev.bethge.shipir.compose;

/**
 * Port for the feature that owns a system-managed deployment (the managed proxy): the compose text with which every run
 * of such a deployment really starts, whichever version it comes from.
 */
public interface SystemManagedImagePin {

    /** {@code storedYaml} with the image references Shipir shipped pinned by digest; everything else unchanged. */
    String pin(String storedYaml);
}
