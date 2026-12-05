package io.radon.core;

import io.radon.core.eventloop.EventLoopGroup;

import java.net.InetSocketAddress;

/** Smallest possible Apollo server: echoes every byte back. Usage: EchoServer [port] [loops] */
public final class EchoServer {

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        EventLoopGroup group = args.length > 1 ? new EventLoopGroup(Integer.parseInt(args[1])) : new EventLoopGroup();
        group.start();
        InetSocketAddress bound = group.listen(new InetSocketAddress(port), (connection, data) -> connection.write(data));
        Runtime.getRuntime().addShutdownHook(new Thread(group::shutdown));
        System.out.println("Apollo echo server listening on " + bound + " with " + group.size() + " event loops");
    }

    private EchoServer() {}
}
