package com.musicplayer.scamusica.model;

public class CrossfadeSettings {
    public static final int DEFAULT_DURATION = 5;

    private Boolean crossfade_enabled;
    private Integer crossfade_duration;

    public boolean isCrossfadeEnabled() {
        return crossfade_enabled != null && crossfade_enabled;
    }

    public void setCrossfadeEnabled(Boolean v) {
        this.crossfade_enabled = v;
    }

    public int getCrossfadeDuration() {
        return (crossfade_duration != null && crossfade_duration > 0)
                ? crossfade_duration
                : DEFAULT_DURATION;
    }

    public void setCrossfadeDuration(Integer v) {
        this.crossfade_duration = v;
    }

    @Override
    public String toString() {
        return "CrossfadeSettings{crossfade_enabled=" + isCrossfadeEnabled()
                + ", crossfade_duration=" + getCrossfadeDuration() + '}';
    }
}
