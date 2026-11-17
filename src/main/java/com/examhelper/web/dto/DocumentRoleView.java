package com.examhelper.web.dto;

public record DocumentRoleView(
        DocumentView document,
        boolean rebuildRequired,
        long revision
) {
}