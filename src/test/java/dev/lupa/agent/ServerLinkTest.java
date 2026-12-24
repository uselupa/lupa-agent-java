package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.Test;

/** What a person sees when the server cannot be used. */
class ServerLinkTest {

    private static String said(String server) throws Exception {
        PrintStream before = System.err;
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        System.setErr(new PrintStream(text, true));
        Thread link = new Thread(new ServerLink(new ProbeRegistry(), server, "orders", "key"));
        try {
            link.start();
            for (int i = 0; i < 100 && text.size() == 0; i++) {
                Thread.sleep(50);
            }
            return text.toString();
        } finally {
            link.interrupt();
            link.join();
            System.setErr(before);
        }
    }

    @Test
    void aWrongKeyIsNamed() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try {
            String text = said("http://127.0.0.1:" + server.getAddress().getPort());
            assertTrue(text.contains("does not accept this agent key"), text);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aServerThatIsNotThereAndAnAddressWithoutHttpAreNamed() throws Exception {
        List<String> texts = new ArrayList<>(List.of(said("http://127.0.0.1:1"), said("127.0.0.1:7400")));
        assertTrue(texts.get(0).contains("nothing answers at http://127.0.0.1:1. Is the Lupa server running there?"), texts.get(0));
        assertTrue(texts.get(1).contains("has to begin with http://"), texts.get(1));
    }
}
