package dev.aldric.common;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/** There is no Redis inside the test process. Tests that need one use this address, and so does the demo. */
public final class LocalRedis {

	public static final String URL = "redis://127.0.0.1:6391";
	public static final String WHY_SKIPPED = "Redis is not running on 127.0.0.1:6391, see README";

	private LocalRedis() {
	}

	/** For {@code @EnabledIf}. With REDIS_REQUIRED=true, as in the workflow, a missing Redis is an error. */
	public static boolean isRunning() {
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress("127.0.0.1", 6391), 500);
			return true;
		}
		catch (IOException e) {
			if ("true".equals(System.getenv("REDIS_REQUIRED"))) {
				throw new IllegalStateException(WHY_SKIPPED, e);
			}
			return false;
		}
	}
}
