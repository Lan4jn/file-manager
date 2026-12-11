package com.lan4jn.file.agent;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ScopedTransferTicketTest {
    private static final String DATA = "agent-data-token-used-in-test-only";
    private static final String ADMIN = "agent-admin-token-used-in-test-only";
    private static final Instant NOW = Instant.parse("2026-02-02T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void downloadTicketBindsEachFieldAndExpiresAtTheSecondBoundary() {
        String ticket = ScopedTransferTicket.issue(DATA, "GET", "zone", "nested/文件.txt", 900,
                "文件.txt", null, CLOCK);
        var payload = ScopedTransferTicket.verify(DATA, ticket, "GET", CLOCK);
        assertEquals("zone", payload.zone());
        assertEquals("nested/文件.txt", payload.key());
        assertEquals("文件.txt", payload.fileName());
        assertEquals(NOW.plusSeconds(900).getEpochSecond(), payload.exp());
        assertThrows(IllegalArgumentException.class, () -> ScopedTransferTicket.verify(DATA, ticket, "GET",
                Clock.fixed(NOW.plusSeconds(900), ZoneOffset.UTC)));
        assertThrows(IllegalArgumentException.class, () -> ScopedTransferTicket.verify(DATA, ticket, "PUT", CLOCK));
        assertThrows(IllegalArgumentException.class, () -> ScopedTransferTicket.verify(ADMIN, ticket, "GET", CLOCK));
        assertThrows(IllegalArgumentException.class, () -> ScopedTransferTicket.verify(DATA,
                (ticket.startsWith("a") ? "b" : "a") + ticket.substring(1), "GET", CLOCK));
        assertThrows(IllegalArgumentException.class, () -> ScopedTransferTicket.verify(DATA,
                ticket + "=", "GET", CLOCK));
    }

    @Test
    void uploadTicketHasUniqueNonceAndValidatesScope() {
        String first = ScopedTransferTicket.issue(DATA, "PUT", "zone", "a+b #.bin", 30, null, 16L, CLOCK);
        String second = ScopedTransferTicket.issue(DATA, "PUT", "zone", "a+b #.bin", 30, null, 16L, CLOCK);
        var content = ScopedTransferTicket.verify(DATA, first, "PUT", CLOCK);
        assertEquals(16L, content.maxSize());
        assertNotEquals(content.nonce(), ScopedTransferTicket.verify(DATA, second, "PUT", CLOCK).nonce());
        for (String key : new String[]{"../escape", "a/../b", "a//b", "a/", "folder\\escape", "NUL.txt"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> ScopedTransferTicket.issue(DATA, "PUT", "zone", key, 30, null, 16L, CLOCK));
        }
        assertThrows(IllegalArgumentException.class,
                () -> ScopedTransferTicket.issue(DATA, "GET", "..", "a", 30, null, null, CLOCK));
        assertThrows(IllegalArgumentException.class,
                () -> ScopedTransferTicket.issue(DATA, "GET", "zone", "a", 901, null, null, CLOCK));
        assertThrows(IllegalArgumentException.class,
                () -> ScopedTransferTicket.issue(DATA, "GET", "zone", "a", 30, "bad\r\nname", null, CLOCK));
    }
}
