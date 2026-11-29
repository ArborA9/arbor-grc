package com.a9.arbor.grc.modules.iam.directory;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * URL shape for Graph invite search. Live Graph is covered by UAT probe; this locks the
 * combinations we must not send ($search+$filter, $search+$expand).
 */
class EntraGraphDirectoryClientTest {

    @Test
    void prefixUrlHasNoSearchOrExpand() {
        String url = EntraGraphDirectoryClient.prefixUsersUrl("ada@");
        assertTrue(url.contains("$filter="));
        assertTrue(url.contains("startswith"));
        assertFalse(url.contains("$search="));
        assertFalse(url.contains("$expand="));
        assertFalse(url.contains("$count="));
    }

    @Test
    void searchUrlHasNoFilterOrExpand() {
        String url = EntraGraphDirectoryClient.searchUsersUrl("ada");
        assertTrue(url.contains("$search="));
        assertTrue(url.contains("$count=true"));
        assertFalse(url.contains("$filter="));
        assertFalse(url.contains("$expand="));
    }
}
