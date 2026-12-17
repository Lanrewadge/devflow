package com.devflow.identity;

import com.devflow.common.ApiException;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class UserService {

    private final JdbcClient jdbc;
    private final String adminRole;

    public UserService(JdbcClient jdbc, @Value("${devflow.security.admin-role}") String adminRole) {
        this.jdbc = jdbc;
        this.adminRole = adminRole;
    }

    // Just-in-time provisioning: the identity provider owns credentials, DevFlow keeps a local user row per OIDC subject
    public CurrentUser fromJwt(Jwt jwt) {
        String email = jwt.getClaimAsString("email");
        if (email == null || email.isBlank()) {
            throw ApiException.forbidden("The access token has no email claim");
        }
        String name = Optional.ofNullable(jwt.getClaimAsString("name")).orElse(jwt.getClaimAsString("preferred_username"));
        return jdbc.sql("""
                        INSERT INTO users (subject, email, display_name, platform_admin)
                        VALUES (:subject, :email, :name, :admin)
                        ON CONFLICT (subject) DO UPDATE
                            SET email = EXCLUDED.email, display_name = EXCLUDED.display_name,
                                platform_admin = EXCLUDED.platform_admin, last_seen_at = now()
                        RETURNING id, subject, email, display_name, platform_admin
                        """)
                .param("subject", jwt.getSubject())
                .param("email", email.toLowerCase())
                .param("name", name)
                .param("admin", hasAdminRole(jwt))
                .query((rs, n) -> new CurrentUser(rs.getObject("id", UUID.class), rs.getString("subject"),
                        rs.getString("email"), rs.getString("display_name"), rs.getBoolean("platform_admin")))
                .single();
    }

    public Optional<UUID> findIdByEmail(String email) {
        return jdbc.sql("SELECT id FROM users WHERE lower(email) = lower(:email)")
                .param("email", email)
                .query(UUID.class)
                .optional();
    }

    private boolean hasAdminRole(Jwt jwt) {
        Object realmAccess = jwt.getClaim("realm_access");
        if (realmAccess instanceof Map<?, ?> access && access.get("roles") instanceof Collection<?> roles && roles.contains(adminRole)) {
            return true;
        }
        return jwt.getClaim("roles") instanceof Collection<?> roles && roles.contains(adminRole);
    }
}
