package com.mspportal.monitoring.dto;

import java.util.ArrayList;
import java.util.List;

public class ImportDeviceResult {
    /** A host that was not imported on purpose, and why. */
    public record Rejected(String externalId, String name, String reason) {
    }

    private int newlyCreated;
    private int updated; // already in the portal: moved to the chosen site, or here from another connection
    private int alreadyImported; // already in the portal and in the chosen site: unchanged
    private int failed;
    private List<Rejected> rejected = new ArrayList<>();

    public ImportDeviceResult() {
    }

    public ImportDeviceResult(int newlyCreated, int updated, int alreadyImported, int failed) {
        this.newlyCreated = newlyCreated;
        this.updated = updated;
        this.alreadyImported = alreadyImported;
        this.failed = failed;
    }

    public int getNewlyCreated() {
        return newlyCreated;
    }

    public void setNewlyCreated(int newlyCreated) {
        this.newlyCreated = newlyCreated;
    }

    public int getUpdated() {
        return updated;
    }

    public void setUpdated(int updated) {
        this.updated = updated;
    }

    public int getAlreadyImported() {
        return alreadyImported;
    }

    public void setAlreadyImported(int alreadyImported) {
        this.alreadyImported = alreadyImported;
    }

    public int getFailed() {
        return failed;
    }

    public void setFailed(int failed) {
        this.failed = failed;
    }

    public List<Rejected> getRejected() {
        return rejected;
    }

    public void setRejected(List<Rejected> rejected) {
        this.rejected = rejected;
    }
}
