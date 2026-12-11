package io.radon.http;
import io.radon.core.eventloop.EventLoopGroup;
import io.radon.http.parser.Http1ChannelHandler;

import java.net.InetSocketAddress;

/**
 * The smallest real Apollo web server. Usage: HelloServer [port] [loops]
 *
 * <pre>
 *   curl -i http://localhost:8080/
 *   curl -i http://localhost:8080/json
 * </pre>
 */
public final class HelloServer {

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        EventLoopGroup group = args.length > 1 ? new EventLoopGroup(Integer.parseInt(args[1])) : new EventLoopGroup();

        Http1ChannelHandler http = new Http1ChannelHandler((request, response) -> {
            switch (request.target()) {
                case "/" -> response.text("Hello from Apollo\n");
                case "/echo" -> response.contentType("application/octet-stream").body(request.bodyBytes());
                case "/json" -> response.contentType("application/json").body("{\"hello\":\"apollo\"}".getBytes());
                default -> response.status(404).text("Not Found\n");
            }
        });

        group.start();
        InetSocketAddress bound = group.listen(new InetSocketAddress(port), http);
        Runtime.getRuntime().addShutdownHook(new Thread(group::shutdown));
        System.out.println("Apollo listening on http://localhost:" + bound.getPort() + " with " + group.size() + " event loops");
    }

    private HelloServer() {}
}