package com.onedrivesync.remote;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AuthCallbackTest {

    @Test
    void readsTheWholeCallbackAddress() {
        Map<String, String> p = Auth.parseCallback(
                "http://localhost:51234/?code=0.AbC-d_e%2Bf&state=XyZ_1&session_state=abc#");
        assertEquals("0.AbC-d_e+f", p.get("code"));
        assertEquals("XyZ_1", p.get("state"));
    }

    @Test
    void ignoresQuotesSpacesAndATrailingFragment() {
        Map<String, String> p = Auth.parseCallback("  \"http://localhost/callback?code=abc&state=s1#x\"  ");
        assertEquals("abc", p.get("code"));
        assertEquals("s1", p.get("state"));
    }

    @Test
    void acceptsJustTheQueryPartAndErrors() {
        assertEquals("abc", Auth.parseCallback("code=abc&state=s").get("code"));
        assertEquals("?code=abc&state=s".length() > 0 ? "abc" : "", Auth.parseCallback("?code=abc&state=s").get("code"));
        Map<String, String> e = Auth.parseCallback(
                "http://localhost/?error=access_denied&error_description=The+user+said+no&state=s");
        assertEquals("access_denied", e.get("error"));
        assertEquals("The user said no", e.get("error_description"));
    }

    @Test
    void rejectsAnythingElse() {
        assertNull(Auth.parseCallback(null));
        assertNull(Auth.parseCallback(""));
        assertNull(Auth.parseCallback("hello"));
        assertNull(Auth.parseCallback("http://localhost/"));
        assertNull(Auth.parseCallback("https://login.microsoftonline.com/common/oauth2/v2.0/authorize?client_id=x"));
    }
}
