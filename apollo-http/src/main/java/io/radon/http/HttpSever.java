package io.radon.http;

import io.radon.core.ChannelHandler;
import io.radon.core.eventloop.EventLoopGroup;
import java.net.InetSocketAddress;

public class HttpSever {
    public static void main(String[] args) throws Exception {

        int port = args.length > 0
                ? Integer.parseInt(args[0])
                : 8080;

        EventLoopGroup group = new EventLoopGroup();

        group.start();

        HttpService service = new HelloService();

        ChannelHandler handler =
                new HttpServerHandler(service);

        InetSocketAddress bound = group.listen(
                new InetSocketAddress(port),
                handler
        );

        Runtime.getRuntime()
                .addShutdownHook(new Thread(group::shutdown));

        System.out.println(
                "Apollo HTTP server listening on " + bound
        );
    }
}
