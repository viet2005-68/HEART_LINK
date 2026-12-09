package com.example.heartlink.notification;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotificationStreamPropertiesTests {
    @Test
    void rejectsNonPositiveCapacitySettings() {
        assertThatThrownBy(() -> new NotificationStreamProperties(0, 1, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationStreamProperties(1, 0, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationStreamProperties(1, 1, 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationStreamProperties(1, 1, 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
