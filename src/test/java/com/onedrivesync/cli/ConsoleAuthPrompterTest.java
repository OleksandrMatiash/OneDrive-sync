package com.onedrivesync.cli;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleAuthPrompterTest {

    private static ConsoleInput input(String text) {
        return new ConsoleInput(new BufferedReader(new StringReader(text)));
    }

    private static PrintStream sink(ByteArrayOutputStream buf) {
        return new PrintStream(buf, true, StandardCharsets.UTF_8);
    }

    @Test
    void aPastedCallbackFinishesTheLoginAndWrongTextIsRejectedWithAHint() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        ConsoleInput in = input("some text\n\nhttp://localhost:5555/?code=abc&state=s\nnext line\n");
        ConsoleAuthPrompter prompter = new ConsoleAuthPrompter(sink(buf), in, false);
        List<String> seen = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);

        Runnable stop = prompter.listenForPastedCallback(text -> {
            seen.add(text);
            boolean ok = text.contains("code=");
            if (ok) {
                done.countDown();
            }
            return ok;
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        stop.run();

        assertEquals(List.of("some text", "http://localhost:5555/?code=abc&state=s"), seen);
        String text = buf.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("not the address from the browser"), text);
        assertTrue(text.contains("signing in"), text);
        assertEquals("next line", in.readLine(), "later input stays for the next question");
    }

    @Test
    void showLoginPrintsTheAddressAndTheInstructions() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        new ConsoleAuthPrompter(sink(buf), input(""), false)
                .showLogin(java.net.URI.create("https://login.microsoftonline.com/x/oauth2/v2.0/authorize?client_id=1"));
        String text = buf.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("https://login.microsoftonline.com/x/oauth2/v2.0/authorize?client_id=1"), text);
        assertTrue(text.contains("paste it here"), text);
    }

    @Test
    void aLineThatArrivesAfterTheLoginFinishedElsewhereIsGivenBack() throws Exception {
        ConsoleInput in = input("y\n");
        ConsoleAuthPrompter prompter = new ConsoleAuthPrompter(sink(new ByteArrayOutputStream()), in, false);
        Runnable stop = prompter.listenForPastedCallback(t -> false);
        stop.run(); // the browser redirect won the race
        assertEquals("y", in.readLine(), "the next question still gets its answer");
        assertNull(in.readLine(), "and then the input has ended");
    }
}
