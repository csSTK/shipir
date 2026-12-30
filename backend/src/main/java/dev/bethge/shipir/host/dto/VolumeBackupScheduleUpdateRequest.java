package dev.bethge.shipir.host.dto;

/** Change a schedule: {@code intervalHours} (1-8760) and {@code keepCount} (1-100); its volume cannot be changed. */
public record VolumeBackupScheduleUpdateRequest(Integer intervalHours, Integer keepCount) {
}
