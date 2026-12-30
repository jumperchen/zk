import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;

/** Turns one run into the XML files Gradle writes: one per class, nested classes on their own. */
class JUnitXml implements TestExecutionListener {
	private static class Case {
		String name, skipped;
		double time;
		Throwable failure;
	}

	private final String root;
	private final Instant start = Instant.now();
	private final Map<String, List<Case>> suites = new LinkedHashMap<>();
	private final Map<String, Long> started = new ConcurrentHashMap<>();
	private TestPlan plan;

	JUnitXml(String root) { this.root = root; }

	@Override public void testPlanExecutionStarted(TestPlan plan) { this.plan = plan; }

	@Override public void executionStarted(TestIdentifier id) { started.put(id.getUniqueId(), System.nanoTime()); }

	@Override public void executionSkipped(TestIdentifier id, String reason) {
		// a repeated or parameterized test has no children yet: it counts as one skipped test, as with Gradle
		if (id.isTest() || id.getSource().orElse(null) instanceof MethodSource) add(id, 0, null, String.valueOf(reason));
		else for (TestIdentifier child : plan.getChildren(id)) executionSkipped(child, reason);
	}

	@Override public void executionFinished(TestIdentifier id, TestExecutionResult result) {
		double time = (System.nanoTime() - started.getOrDefault(id.getUniqueId(), System.nanoTime())) / 1e9;
		Throwable failure = result.getThrowable().orElse(null);
		if (id.isTest()) {
			boolean aborted = result.getStatus() == TestExecutionResult.Status.ABORTED;
			add(id, time, aborted ? null : failure, aborted ? String.valueOf(failure) : null);
		} else if (failure != null) {
			Case c = add(id, 0, failure, null);
			c.name = suites.get(classOf(id)).size() == 1 ? "initializationError" : "executionError";
		}
	}

	void failed(Throwable failure) {
		Case c = new Case();
		c.name = "initializationError";
		c.failure = failure;
		suites.computeIfAbsent(root, k -> new ArrayList<>()).add(c);
	}

	private synchronized Case add(TestIdentifier id, double time, Throwable failure, String skipped) {
		Case c = new Case();
		c.name = id.getLegacyReportingName();
		c.time = time;
		c.failure = failure;
		c.skipped = skipped;
		suites.computeIfAbsent(classOf(id), k -> new ArrayList<>()).add(c);
		return c;
	}

	private String classOf(TestIdentifier id) {
		TestSource s = id.getSource().orElse(null);
		String name = s instanceof MethodSource ? ((MethodSource) s).getClassName() : s instanceof ClassSource ? ((ClassSource) s).getClassName() : root;
		// an inherited test method names the class that declares it
		return name.equals(root) || name.startsWith(root + "$") ? name : root;
	}

	Map<String, String> suites(String out, String err) throws Exception {
		Map<String, String> files = new LinkedHashMap<>();
		for (Map.Entry<String, List<Case>> e : suites.entrySet()) {
			List<Case> cases = e.getValue();
			StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"").append(esc(e.getKey()))
					.append("\" tests=\"").append(cases.size()).append("\" skipped=\"").append(cases.stream().filter(c -> c.skipped != null).count())
					.append("\" failures=\"").append(cases.stream().filter(c -> c.failure != null).count()).append("\" errors=\"0\" timestamp=\"")
					.append(start.truncatedTo(ChronoUnit.MILLIS)).append("\" hostname=\"").append(esc(InetAddress.getLocalHost().getHostName()))
					.append("\" time=\"").append(sec(cases.stream().mapToDouble(c -> c.time).sum())).append("\">\n  <properties/>\n");
			for (Case c : cases) {
				b.append("  <testcase name=\"").append(esc(c.name)).append("\" classname=\"").append(esc(e.getKey())).append("\" time=\"").append(sec(c.time)).append('"');
				if (c.failure != null) b.append(">\n    <failure message=\"").append(esc(c.failure.toString())).append("\" type=\"")
						.append(esc(c.failure.getClass().getName())).append("\">").append(esc(trace(c.failure))).append("</failure>\n  </testcase>\n");
				else b.append(c.skipped != null ? ">\n    <skipped/>\n  </testcase>\n" : "/>\n");
			}
			files.put(e.getKey(), b.append("  <system-out>").append(cdata(out)).append("</system-out>\n  <system-err>").append(cdata(err))
					.append("</system-err>\n</testsuite>\n").toString());
		}
		return files;
	}

	private static String sec(double s) { return String.format(Locale.ROOT, "%.3f", s); }

	private static String trace(Throwable t) {
		StringWriter w = new StringWriter();
		t.printStackTrace(new PrintWriter(w));
		return w.toString();
	}

	private static String legal(String s) { return s.replaceAll("[^\\t\\n\\r\\x20-\\uD7FF\\uE000-\\uFFFD\\x{10000}-\\x{10FFFF}]", "?"); }

	private static String esc(String s) {
		return legal(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("\n", "&#10;");
	}

	private static String cdata(String s) { return "<![CDATA[" + legal(s).replace("]]>", "]]]]><![CDATA[>") + "]]>"; }
}
