package com.devflow.teams;

public enum TeamRole {
    VIEWER, DEVELOPER, MAINTAINER, OWNER;

    public boolean atLeast(TeamRole other) {
        return compareTo(other) >= 0;
    }
}
