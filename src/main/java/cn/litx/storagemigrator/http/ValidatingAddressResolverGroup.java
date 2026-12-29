package cn.litx.storagemigrator.http;

import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * DNS resolver group that validates every resolved address against the
 * outbound address policy and returns the vetted addresses for the connection,
 * preventing DNS rebinding between validation and connect.
 */
final class ValidatingAddressResolverGroup extends AddressResolverGroup<InetSocketAddress> {

    private final boolean allowPrivateOrLoopback;

    ValidatingAddressResolverGroup(boolean allowPrivateOrLoopback) {
        this.allowPrivateOrLoopback = allowPrivateOrLoopback;
    }

    @Override
    protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
        return new Resolver(executor, allowPrivateOrLoopback);
    }

    private static final class Resolver implements AddressResolver<InetSocketAddress> {

        private final EventExecutor executor;
        private final boolean allowPrivateOrLoopback;

        private Resolver(EventExecutor executor, boolean allowPrivateOrLoopback) {
            this.executor = executor;
            this.allowPrivateOrLoopback = allowPrivateOrLoopback;
        }

        @Override
        public boolean isSupported(SocketAddress address) {
            return address instanceof InetSocketAddress;
        }

        @Override
        public boolean isResolved(SocketAddress address) {
            return address instanceof InetSocketAddress inet && !inet.isUnresolved();
        }

        @Override
        public Future<InetSocketAddress> resolve(SocketAddress address) {
            return resolve(address, executor.newPromise());
        }

        @Override
        public Future<InetSocketAddress> resolve(SocketAddress address,
            Promise<InetSocketAddress> promise) {
            try {
                var all = resolveAllNow(address);
                promise.setSuccess(all.get(0));
            } catch (Throwable error) {
                promise.setFailure(error);
            }
            return promise;
        }

        @Override
        public Future<List<InetSocketAddress>> resolveAll(SocketAddress address) {
            return resolveAll(address, executor.newPromise());
        }

        @Override
        public Future<List<InetSocketAddress>> resolveAll(SocketAddress address,
            Promise<List<InetSocketAddress>> promise) {
            try {
                promise.setSuccess(resolveAllNow(address));
            } catch (Throwable error) {
                promise.setFailure(error);
            }
            return promise;
        }

        @Override
        public void close() {
            // No shared resources to release.
        }

        private List<InetSocketAddress> resolveAllNow(SocketAddress address)
            throws UnknownHostException {
            if (!(address instanceof InetSocketAddress inet)) {
                throw new UnsupportedOperationException(
                    "Unsupported address type: " + address);
            }
            var host = inet.getHostString();
            var port = inet.getPort();
            var resolved = InetAddress.getAllByName(host);
            if (resolved == null || resolved.length == 0) {
                throw new UnknownHostException(host);
            }
            var validated = new ArrayList<InetSocketAddress>(resolved.length);
            for (var candidate : resolved) {
                if (IpAddressPolicy.isForbidden(candidate, allowPrivateOrLoopback)) {
                    throw new BlockedAddressException("Address is not allowed: " + host);
                }
                validated.add(new InetSocketAddress(candidate, port));
            }
            return validated;
        }
    }
}
