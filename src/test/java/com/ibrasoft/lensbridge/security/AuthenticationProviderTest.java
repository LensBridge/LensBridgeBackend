package com.ibrasoft.lensbridge.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An unverified account is reported as unverified only to someone who knows its password;
 * to anyone else it looks like any other wrong password.
 */
class AuthenticationProviderTest {

    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final Map<String, User> users = Map.of(
            "verified@mail.utoronto.ca", user("verified@mail.utoronto.ca", true),
            "unverified@mail.utoronto.ca", user("unverified@mail.utoronto.ca", false));
    private final UserDetailsService service = username -> {
        User u = users.get(username);
        if (u == null) throw new UsernameNotFoundException(username);
        return u;
    };
    private final DaoAuthenticationProvider provider =
            WebSecurityConfig.buildAuthenticationProvider(service, encoder);

    private User user(String email, boolean verified) {
        return (User) User.withUsername(email)
                .password(encoder.encode("right-password"))
                .authorities("ROLE_USER")
                .disabled(!verified)
                .build();
    }

    private Object signIn(String email, String password) {
        return provider.authenticate(new UsernamePasswordAuthenticationToken(email, password));
    }

    @Test
    void aVerifiedAccountSignsIn() {
        assertThat(signIn("verified@mail.utoronto.ca", "right-password")).isNotNull();
    }

    @Test
    void anUnverifiedAccountWithTheWrongPasswordLooksLikeAnyWrongPassword() {
        assertThatThrownBy(() -> signIn("unverified@mail.utoronto.ca", "wrong-password"))
                .isInstanceOf(BadCredentialsException.class);
    }

    @Test
    void anUnverifiedAccountWithTheRightPasswordIsToldToVerify() {
        assertThatThrownBy(() -> signIn("unverified@mail.utoronto.ca", "right-password"))
                .isInstanceOf(DisabledException.class);
    }

    @Test
    void anUnknownEmailLooksLikeAWrongPassword() {
        assertThatThrownBy(() -> signIn("nobody@mail.utoronto.ca", "right-password"))
                .isInstanceOf(BadCredentialsException.class);
    }
}
