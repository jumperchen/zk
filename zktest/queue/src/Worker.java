import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Asks the queue for a test class, runs it, sends its JUnit XML back, and asks again.
 * Usage: QUEUE_TOKEN=T java [-Dqueue.includeTags=a,b] [-Dqueue.excludeTags=a,b] [-Dqueue.maxClasses=20] [-Dqueue.until=EPOCH_SECONDS] Worker URL ID KIND
 * It also ends after the running class when the file named by QUEUE_STOP exists.
 * Exit code: 0 nothing to do now or a limit was reached, 11 the queue cannot be reached.
 */
public class Worker {
	private static final long PATIENCE = Long.getLong("queue.patience", 60) * 1000;
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(PATIENCE / 3)).build();
	private final String url, id, kind, token = System.getenv().getOrDefault("QUEUE_TOKEN", "");
	private final Tee out = new Tee(System.out), err = new Tee(System.err);
	private final ScheduledExecutorService beat = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "queue-beat");
		t.setDaemon(true);
		return t;
	});

	Worker(String url, String id, String kind) {
		this.url = url;
		this.id = id;
		this.kind = kind;
	}

	public static void main(String[] args) throws Exception {
		System.exit(new Worker(args[0], args[1], args[2]).run());
	}

	private int run() throws Exception {
		int maxClasses = Integer.getInteger("queue.maxClasses", 20);
		long until = Long.getLong("queue.until", Long.MAX_VALUE / 1000) * 1000;
		Path stop = Path.of(System.getenv().getOrDefault("QUEUE_STOP", "stop"));
		PrintStream console = System.out;
		System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
		System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
		Launcher launcher = LauncherFactory.create();
		for (int n = 0; n < maxClasses && System.currentTimeMillis() < until && !Files.exists(stop); n++) {
			HttpResponse<String> next = call("/next", Map.of(), null);
			if (next == null) return 11;
			if (next.statusCode() == 202 || next.statusCode() == 204) return 0;
			if (next.statusCode() != 200) throw new IllegalStateException("/next " + next.statusCode() + " " + next.body());
			console.println("[" + id + "] " + kind + " " + next.body());
			if (!runClass(launcher, next.body())) return 11;
		}
		return 0;
	}

	/** Returns false when the queue does not answer. */
	private boolean runClass(Launcher launcher, String name) throws Exception {
		ScheduledFuture<?> beating = beat.scheduleAtFixedRate(() -> {
			try {
				call("/beat", Map.of("class", name), null);
			} catch (Exception e) {
				// the next beat tries again; the queue takes the class back when none arrives
			}
		}, 5, 5, TimeUnit.SECONDS);
		try {
			out.buffer.reset();
			err.buffer.reset();
			JUnitXml xml = new JUnitXml(name);
			LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectClass(name));
			String include = System.getProperty("queue.includeTags", ""), exclude = System.getProperty("queue.excludeTags", "");
			if (!include.isEmpty()) request.filters(TagFilter.includeTags(List.of(include.split(","))));
			if (!exclude.isEmpty()) request.filters(TagFilter.excludeTags(List.of(exclude.split(","))));
			try {
				launcher.execute(request.build(), xml);
			} catch (RuntimeException | LinkageError e) {
				xml.failed(e); // for example the class does not exist
			}
			for (Map.Entry<String, String> e : xml.suites(out.text(), err.text()).entrySet())
				if (call("/result", Map.of("class", name, "suite", e.getKey()), e.getValue()) == null) return false;
			return call("/done", Map.of("class", name), null) != null;
		} finally {
			beating.cancel(false);
		}
	}

	/** Returns null when the queue does not answer for 60 seconds, also when it takes the connection and says nothing. */
	private HttpResponse<String> call(String path, Map<String, String> args, String body) throws InterruptedException {
		StringBuilder q = new StringBuilder(url).append(path).append("?worker=").append(enc(id)).append("&kind=").append(enc(kind));
		args.forEach((k, v) -> q.append('&').append(k).append('=').append(enc(v)));
		HttpRequest request = HttpRequest.newBuilder(URI.create(q.toString())).header("X-Token", token).timeout(Duration.ofMillis(PATIENCE / 3))
				.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
		for (long end = System.currentTimeMillis() + PATIENCE; System.currentTimeMillis() < end;) {
			try {
				return http.send(request, HttpResponse.BodyHandlers.ofString());
			} catch (IOException e) {
				Thread.sleep(1000);
			}
		}
		return null;
	}

	private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

	/** Keeps what a test prints, and still prints it. */
	private static class Tee extends OutputStream {
		final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
		private final PrintStream console;
		Tee(PrintStream console) { this.console = console; }
		@Override public void write(int b) { buffer.write(b); console.write(b); }
		@Override public void write(byte[] b, int off, int len) { buffer.write(b, off, len); console.write(b, off, len); }
		@Override public void flush() { console.flush(); }
		String text() { return buffer.toString(StandardCharsets.UTF_8); }
	}
}
