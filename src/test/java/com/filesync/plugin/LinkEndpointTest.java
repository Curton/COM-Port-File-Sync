package com.filesync.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Tests for the {@link LinkEndpoint} value factory. */
class LinkEndpointTest {

    @Test
    void ofWithIdOnlyUsesTheIdAsDescription() {
        LinkEndpoint endpoint = LinkEndpoint.of("hidlink:A");

        assertEquals("hidlink:A", endpoint.id());
        assertEquals("hidlink:A", endpoint.describe());
        assertEquals("hidlink:A", endpoint.toString());
    }

    @Test
    void ofWithDescriptionExposesBoth() {
        LinkEndpoint endpoint = LinkEndpoint.of("hidlink:B", "COM7 (USB serial 1234)");

        assertEquals("hidlink:B", endpoint.id());
        assertEquals("COM7 (USB serial 1234)", endpoint.describe());
        assertEquals("hidlink:B", endpoint.toString());
    }

    @Test
    void ofFallsBackToIdWhenDescriptionIsNullOrEmpty() {
        assertEquals("hidlink:A", LinkEndpoint.of("hidlink:A", null).describe());
        assertEquals("hidlink:A", LinkEndpoint.of("hidlink:A", "").describe());
    }

    @Test
    void ofRejectsNullOrEmptyId() {
        assertThrows(IllegalArgumentException.class, () -> LinkEndpoint.of(null));
        assertThrows(IllegalArgumentException.class, () -> LinkEndpoint.of(""));
        assertThrows(IllegalArgumentException.class, () -> LinkEndpoint.of(null, "detail"));
        assertThrows(IllegalArgumentException.class, () -> LinkEndpoint.of("", "detail"));
    }
}
