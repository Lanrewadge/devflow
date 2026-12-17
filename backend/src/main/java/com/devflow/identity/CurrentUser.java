package com.devflow.identity;

import java.util.UUID;

public record CurrentUser(UUID id, String subject, String email, String displayName, boolean platformAdmin) {
}
