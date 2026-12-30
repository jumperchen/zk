import java.io.PrintStream;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Appends "KIND CLASS" to LIST for each candidate class that has a test left after the tag filters, and " docker" when it starts containers.
 * Usage: java [-Dqueue.includeTags=a,b] [-Dqueue.excludeTags=a,b] ListTests KIND CANDIDATES LIST
 */
public class ListTests {
	public static void main(String[] args) throws Exception {
		List<DiscoverySelector> selectors = new ArrayList<>();
		for (String name : Files.readAllLines(Path.of(args[1]))) {
			Class<?> c = Class.forName(name, false, ListTests.class.getClassLoader());
			// the names renameNoA11yTestResult keeps, so the ones the Jenkins report shows; JUnit runs an inner class with its outer class
			if (name.matches(".*Test(\\$.*)?") && !c.isAnonymousClass() && !c.isLocalClass() && (!c.isMemberClass() || Modifier.isStatic(c.getModifiers()))) selectors.add(DiscoverySelectors.selectClass(c));
		}
		LauncherDiscoveryRequestBuilder request = LauncherDiscoveryRequestBuilder.request().selectors(selectors);
		String include = System.getProperty("queue.includeTags", ""), exclude = System.getProperty("queue.excludeTags", "");
		if (!include.isEmpty()) request.filters(TagFilter.includeTags(List.of(include.split(","))));
		if (!exclude.isEmpty()) request.filters(TagFilter.excludeTags(List.of(exclude.split(","))));
		TestPlan plan = LauncherFactory.create().discover(request.build());
		TreeSet<String> lines = new TreeSet<>();
		for (TestIdentifier engine : plan.getRoots()) for (TestIdentifier id : plan.getChildren(engine))
			if (id.getSource().orElse(null) instanceof ClassSource) lines.add(line(args[0], (ClassSource) id.getSource().get()));
		Files.write(Path.of(args[2]), lines, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
		System.out.println(args[0] + ": " + selectors.size() + " candidates, " + lines.size() + " classes with tests");
		System.exit(0);
	}

	/** DockerWebDriverTestCase, DockerFirefoxDriverTestCase and what extends them, such as TouchWebDriverTestCase. */
	private static String line(String kind, ClassSource source) {
		boolean docker = false;
		for (Class<?> c = source.getJavaClass(); c != null; c = c.getSuperclass()) docker |= c.getSimpleName().startsWith("Docker");
		return kind + " " + source.getClassName() + (docker ? " docker" : "");
	}
}
