package org.busystack.dav.security.password;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PasswordPolicyTest {
  @Test
  void countsUnicodeCodePointsAcrossTheFormerBcryptBoundary() {
    assertThatCode(() -> PasswordPolicy.validate("😀".repeat(14))).doesNotThrowAnyException();
    assertThatThrownBy(() -> PasswordPolicy.validate("😀".repeat(7)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatCode(() -> PasswordPolicy.validate("é".repeat(36))).doesNotThrowAnyException();
    assertThatCode(() -> PasswordPolicy.validate("é".repeat(37))).doesNotThrowAnyException();
    assertThatCode(() -> PasswordPolicy.validate("a".repeat(72))).doesNotThrowAnyException();
    assertThatCode(() -> PasswordPolicy.validate("a".repeat(73))).doesNotThrowAnyException();
    assertThatCode(() -> PasswordPolicy.validate("界".repeat(256))).doesNotThrowAnyException();
    assertThatThrownBy(() -> PasswordPolicy.validate("界".repeat(257)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PasswordPolicy.validate("valid length prefix" + '\uD800'))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
