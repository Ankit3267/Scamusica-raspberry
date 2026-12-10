package com.musicplayer.scamusica.model;

import java.util.Objects;

/**
 * Represents a playlist sequence with optional schedule metadata and Normal Sequence state.
 */
public class PlaylistSequence {
    private Integer id;
    private String title;
    private String startTime;
    private String endTime;
    private String scheduleType;
    private boolean isActiveNormal;

    public PlaylistSequence() {
    }

    public PlaylistSequence(String title, String startTime, String endTime) {
        this.title = title;
        this.startTime = startTime;
        this.endTime = endTime;
        this.scheduleType = (startTime != null && endTime != null) ? "scheduled" : "normal";
        this.isActiveNormal = false;
    }

    public PlaylistSequence(Integer id, String title, String startTime, String endTime, String scheduleType, boolean isActiveNormal) {
        this.id = id;
        this.title = title;
        this.startTime = startTime;
        this.endTime = endTime;
        this.scheduleType = scheduleType != null ? scheduleType : ((startTime != null && endTime != null) ? "scheduled" : "normal");
        this.isActiveNormal = isActiveNormal;
    }

    public Integer getId() {
        return id;
    }

    public void setId(Integer id) {
        this.id = id;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getStartTime() {
        return startTime;
    }

    public void setStartTime(String startTime) {
        this.startTime = startTime;
    }

    public String getEndTime() {
        return endTime;
    }

    public void setEndTime(String endTime) {
        this.endTime = endTime;
    }

    public String getScheduleType() {
        return scheduleType;
    }

    public void setScheduleType(String scheduleType) {
        this.scheduleType = scheduleType;
    }

    public boolean isActiveNormal() {
        return isActiveNormal;
    }

    public void setActiveNormal(boolean activeNormal) {
        isActiveNormal = activeNormal;
    }

    public boolean isScheduled() {
        return "scheduled".equalsIgnoreCase(scheduleType) || (startTime != null && endTime != null);
    }

    public boolean isDefault() {
        return "default".equalsIgnoreCase(scheduleType) || "Default".equalsIgnoreCase(title);
    }

    public boolean isNormal() {
        return !isScheduled() && !isDefault();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof PlaylistSequence)) return false;
        PlaylistSequence that = (PlaylistSequence) o;
        return isActiveNormal == that.isActiveNormal &&
                Objects.equals(id, that.id) &&
                Objects.equals(title, that.title) &&
                Objects.equals(startTime, that.startTime) &&
                Objects.equals(endTime, that.endTime) &&
                Objects.equals(scheduleType, that.scheduleType);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, title, startTime, endTime, scheduleType, isActiveNormal);
    }
}
