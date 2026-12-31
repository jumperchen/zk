import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hands out test classes, one at a time, to the workers that ask for them, and collects their JUnit XML.
 * LIST has one "KIND CLASS" or "KIND CLASS docker" per line; a kind is a Gradle test task, with its own JVM arguments and its own folder in OUT.
 * Two classes of one ticket, such as F102_ZK_5640_1Test and F102_ZK_5640_2Test, never run at the same time: they may share a file.
 * So a ticket with many classes comes first: at the end its classes would run one after the other while the other workers have nothing to do.
 * A class that starts containers (docker) runs alone on its machine: Chrome drops what it is loading when a Docker network comes or goes
 * (net::ERR_NETWORK_CHANGED). A machine that runs nothing takes these classes first; its other workers wait. The ID of a worker is MACHINE-NUMBER.
 * Usage: QUEUE_TOKEN=T java [-Dhost=127.0.0.1] [-Dlease=30] [-DmaxRun=900] [-Dattempts=2] [-DidleExit=300] [-DnoA11y=true] QueueServer PORT LIST OUT
 * Exit code: 0 every class has a result, 2 a class has none, 4 no worker asked for idleExit seconds, 5 an error in the queue itself
 * (3 with -XX:+ExitOnOutOfMemoryError). It never stays alive without answering: the workers would keep their machines.
 */
public class QueueServer {
	enum State { WAITING, LEASED, DONE, LOST }
	private static final Pattern TICKET = Pattern.compile("ZK_\\d+");
	private static final int BIG_TICKET = 8; // classes

	static class Item {
		final String kind, name, ticket;
		final boolean docker;
		State state = State.WAITING;
		String worker;
		long started, until;
		int attempts;
		final Map<String, byte[]> files = new HashMap<>();
		Item(String line) {
			String[] a = line.split(" ");
			kind = a[0];
			name = a[1];
			docker = a.length > 2 && a[2].equals("docker");
			Matcher m = TICKET.matcher(name);
			ticket = m.find() ? m.group() : name;
		}
	}

	private final Map<String, Item> items = new LinkedHashMap<>();
	private final Map<String, Deque<Item>> waiting = new HashMap<>();
	private final Map<String, Integer> doneBy = new TreeMap<>();
	private final Path out;
	private final String token = System.getenv().getOrDefault("QUEUE_TOKEN", "");
	private final long lease = Long.getLong("lease", 30) * 1000, maxRun = Long.getLong("maxRun", 900) * 1000;
	private final int attempts = Integer.getInteger("attempts", 2);
	private final long start = System.currentTimeMillis();
	private long lastContact = start;
	private final boolean noA11y = Boolean.getBoolean("noA11y");
	private int handedBack, duplicates;

	QueueServer(List<String> names, Path out) {
		this.out = out;
		for (String name : names) {
			if (name.isBlank()) continue;
			Item it = new Item(name.trim());
			items.putIfAbsent(it.kind + " " + it.name, it);
		}
		Map<String, Integer> size = new HashMap<>();
		for (Item it : items.values()) size.merge(it.ticket, 1, Integer::sum);
		List<Item> order = new ArrayList<>(items.values());
		order.sort(Comparator.comparingInt(it -> size.get(it.ticket) < BIG_TICKET ? 0 : -size.get(it.ticket)));
		for (Item it : order) waiting.computeIfAbsent(it.kind, k -> new ArrayDeque<>()).add(it);
	}

	public static void main(String[] args) throws Exception {
		Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
			try {
				e.printStackTrace();
			} finally {
				Runtime.getRuntime().halt(5);
			}
		});
		Path out = Files.createDirectories(Path.of(args[2]));
		QueueServer queue = new QueueServer(Files.readAllLines(Path.of(args[1])), out);
		if (queue.token.isEmpty()) throw new IllegalArgumentException("QUEUE_TOKEN is required");
		HttpServer http = HttpServer.create(new InetSocketAddress(System.getProperty("host", "127.0.0.1"), Integer.parseInt(args[0])), 0);
		http.createContext("/", queue::handle);
		http.setExecutor(Executors.newFixedThreadPool(8));
		http.start();
		queue.log("ready, " + queue.items.size() + " classes, port " + http.getAddress().getPort());
		int code;
		while ((code = queue.exitCode()) < 0) Thread.sleep(200);
		Thread.sleep(3000); // the workers still have to hear that nothing is left
		http.stop(0);
		String summary = queue.summary();
		Files.writeString(out.resolveSibling(out.getFileName() + "-summary.txt"), summary);
		System.out.print(summary);
		System.exit(code);
	}

	private void handle(HttpExchange x) throws IOException {
		try (x) {
			if (!token.equals(x.getRequestHeaders().getFirst("X-Token"))) {
				reply(x, 403, "wrong token");
				return;
			}
			byte[] body = x.getRequestBody().readAllBytes();
			Map<String, String> q = query(x.getRequestURI().getRawQuery());
			String path = x.getRequestURI().getPath(), worker = q.getOrDefault("worker", "?"), kind = q.getOrDefault("kind", "");
			synchronized (this) {
				lastContact = System.currentTimeMillis();
				takeBackExpired();
				if (path.equals("/next")) next(x, worker, free(kind, worker), kind);
				else if (path.equals("/peek")) reply(x, free(kind, worker) == null ? leftOver(kind) : 200, "");
				else if (path.equals("/gone")) gone(x, worker);
				else if (path.equals("/status")) reply(x, 200, status());
				else {
					Item it = items.get(kind + " " + q.get("class"));
					if (it == null) reply(x, 404, "not in the list");
					else if (path.equals("/beat")) beat(x, it, worker);
					else if (path.equals("/result")) result(x, it, worker, q.get("suite"), body);
					else if (path.equals("/done")) done(x, it, worker);
					else reply(x, 404, "");
				}
			}
		}
	}

	/** The first waiting class that may run now on the machine of this worker. */
	private Item free(String kind, String worker) {
		Set<String> running = new HashSet<>();
		boolean busy = false, docker = false;
		for (Item i : items.values()) {
			if (i.state != State.LEASED) continue;
			running.add(i.ticket);
			if (machine(i.worker).equals(machine(worker))) {
				busy = true;
				docker |= i.docker;
			}
		}
		if (docker) return null;
		boolean dockerNow = !busy && items.values().stream().anyMatch(i -> i.docker && i.state == State.WAITING && !running.contains(i.ticket));
		for (Item i : waiting.getOrDefault(kind, new ArrayDeque<>())) if (i.docker == dockerNow && !running.contains(i.ticket)) return i;
		return null;
	}

	private static String machine(String worker) { return worker.replaceFirst("-\\d+$", ""); }

	/** 202: nothing to hand out now, but a class waits for another one or may still come back. 204: this kind is finished. */
	private int leftOver(String kind) {
		return items.values().stream().anyMatch(i -> i.kind.equals(kind) && (i.state == State.LEASED || i.state == State.WAITING)) ? 202 : 204;
	}

	private void next(HttpExchange x, String worker, Item it, String kind) throws IOException {
		if (it == null) {
			reply(x, leftOver(kind), "");
			return;
		}
		waiting.get(kind).remove(it);
		it.state = State.LEASED;
		it.worker = worker;
		it.attempts++;
		it.files.clear();
		it.started = System.currentTimeMillis();
		it.until = it.started + lease;
		reply(x, 200, it.name);
	}

	/** The JVM of a worker ended in the middle of a class: do not wait for its lease. */
	private void gone(HttpExchange x, String worker) throws IOException {
		for (Item it : items.values()) if (it.state == State.LEASED && worker.equals(it.worker)) it.until = 0;
		takeBackExpired();
		reply(x, 200, "");
	}

	private void beat(HttpExchange x, Item it, String worker) throws IOException {
		long now = System.currentTimeMillis();
		boolean mine = it.state == State.LEASED && worker.equals(it.worker) && now - it.started < maxRun;
		if (mine) it.until = now + lease;
		reply(x, mine ? 200 : 409, "");
	}

	private void result(HttpExchange x, Item it, String worker, String suite, byte[] xml) throws IOException {
		if (it.state != State.LEASED || !worker.equals(it.worker)) {
			reply(x, 409, "");
		} else if (suite == null || !suite.matches("[\\w.$]+") || !(suite.equals(it.name) || suite.startsWith(it.name + "$"))) {
			reply(x, 400, "suite does not belong to the class");
		} else {
			it.files.put(suite, xml);
			reply(x, 200, "");
		}
	}

	private void done(HttpExchange x, Item it, String worker) throws IOException {
		if (it.state != State.LEASED || !worker.equals(it.worker)) {
			duplicates++;
			reply(x, 409, ""); // it was handed to another worker, whose result counts
			return;
		}
		for (Map.Entry<String, byte[]> e : it.files.entrySet()) {
			write(it, e.getKey(), new String(e.getValue(), StandardCharsets.UTF_8));
		}
		it.files.clear(); // on disk now; the results of a full run are over 300 MB
		it.state = State.DONE;
		doneBy.merge(worker, 1, Integer::sum);
		reply(x, 200, "");
	}

	private void takeBackExpired() throws IOException {
		long now = System.currentTimeMillis();
		for (Item it : items.values()) {
			if (it.state != State.LEASED || now < it.until) continue;
			it.files.clear();
			log("no sign of " + it.worker + ", take back " + it.name + " (attempt " + it.attempts + ")");
			if (it.attempts < attempts) {
				handedBack++;
				it.state = State.WAITING;
				waiting.get(it.kind).addFirst(it);
			} else {
				it.state = State.LOST;
				write(it, it.name, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"" + it.name
						+ "\" tests=\"1\" skipped=\"0\" failures=\"1\" errors=\"0\" time=\"0\">\n  <testcase name=\"noResult\" classname=\"" + it.name
						+ "\" time=\"0\"><failure message=\"the worker died or hung " + it.attempts + " times\" type=\"NoResult\"/></testcase>\n</testsuite>\n");
			}
		}
	}

	/** The file and suite names Gradle's renameNoA11yTestResult gives. */
	private void write(Item it, String suite, String xml) throws IOException {
		if (noA11y) xml = xml.replaceFirst("(<testsuite name=\"[^\"]*)\"", "$1(NO_A11Y)\"");
		Files.writeString(Files.createDirectories(out.resolve(it.kind)).resolve("TEST-" + suite + (noA11y ? "NO_A11Y" : "") + ".xml"), xml);
	}

	private synchronized int exitCode() throws IOException {
		takeBackExpired();
		if (items.values().stream().allMatch(i -> i.state == State.DONE || i.state == State.LOST))
			return items.values().stream().anyMatch(i -> i.state == State.LOST) ? 2 : 0;
		return System.currentTimeMillis() - lastContact > Long.getLong("idleExit", 300) * 1000 ? 4 : -1;
	}

	private String status() {
		Map<State, Integer> n = new TreeMap<>();
		for (Item i : items.values()) n.merge(i.state, 1, Integer::sum);
		return n + " by " + doneBy + "\n";
	}

	private synchronized String summary() {
		List<String> missing = new ArrayList<>();
		for (Item i : items.values()) if (i.state != State.DONE) missing.add(i.kind + " " + i.name + " (" + i.state + ")");
		return "classes " + items.size() + ", with a result " + (items.size() - missing.size()) + ", handed out again " + handedBack
				+ ", late results ignored " + duplicates + ", " + (System.currentTimeMillis() - start) / 1000 + " s\nby worker " + doneBy
				+ "\nwithout a result " + missing + "\n";
	}

	private void log(String s) { System.out.println("[queue] " + s); }

	private static void reply(HttpExchange x, int code, String s) throws IOException {
		byte[] b = s.getBytes(StandardCharsets.UTF_8);
		x.sendResponseHeaders(code, b.length == 0 || code == 204 ? -1 : b.length);
		if (b.length > 0 && code != 204) x.getResponseBody().write(b);
	}

	private static Map<String, String> query(String raw) {
		Map<String, String> m = new HashMap<>();
		if (raw != null) for (String p : raw.split("&")) {
			int i = p.indexOf('=');
			if (i > 0) m.put(p.substring(0, i), URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8));
		}
		return m;
	}
}
