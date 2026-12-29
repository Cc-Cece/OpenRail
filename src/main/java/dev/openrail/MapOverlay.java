package dev.openrail;

/**
 * A web-map integration adapter. Kept as an interface so the main plugin never references an optional
 * dependency's classes directly; implementations are only loaded when their map plugin is present.
 */
public interface MapOverlay {

    /** Human-readable name of this web-map integration (e.g. "BlueMap", "Pl3xMap", "squaremap", "Dynmap"). */
    String name();

    void start();

    /** Rebuilds markers from the latest {@link WebMapData.Snapshot}. Called on the server thread. */
    void refresh(WebMapData.Snapshot snapshot);

    void shutdown();
}
