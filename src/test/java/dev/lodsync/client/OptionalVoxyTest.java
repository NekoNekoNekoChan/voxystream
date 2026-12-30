package dev.lodsync.client;

import java.lang.reflect.Proxy;
import java.util.Map;
import net.fabricmc.loader.api.metadata.CustomValue;
import org.junit.Test;
import static org.junit.Assert.*;

public class OptionalVoxyTest {
    private static final Map<String,String> RELEASES = Map.of(
            "0.2.20-beta", "5bf33350a1cc7bb7e2b5d947b236c56d878b8a7d",
            "0.2.21-beta", "1db539c05e86e9d655f4ba4af1a349ef239c938f"
    );

    private static CustomValue value(String text) {
        return (CustomValue) Proxy.newProxyInstance(CustomValue.class.getClassLoader(),
                new Class<?>[]{CustomValue.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> text == null ? CustomValue.CvType.NUMBER : CustomValue.CvType.STRING;
                    case "getAsString" -> java.util.Objects.requireNonNull(text);
                    default -> throw new AssertionError("Invalid metadata access " + method);
                });
    }

    @Test public void onlyMatchingReleasePairs() {
        RELEASES.forEach((version, expected) -> RELEASES.values().forEach(commit ->
                assertEquals(version, expected.equals(commit), OptionalVoxy.supported(version, value(commit)))));
    }

    @Test public void rejectsUnknownVersionsEvenWithKnownCommit() {
        var commit = value(RELEASES.values().iterator().next());
        for (String version : new String[]{null, "", "0.2.16-beta", "0.2.22-beta", "0.2.18-beta+local"})
            assertFalse(OptionalVoxy.supported(version, commit));
    }

    @Test public void rejectsMissingNonStringAndAlteredCommits() {
        RELEASES.forEach((version, sha) -> {
            assertFalse(OptionalVoxy.supported(version, null));
            assertFalse(OptionalVoxy.supported(version, value(null)));
            for (String bad : new String[]{"", sha.substring(0,7), sha+" ", sha.toUpperCase(), "0".repeat(40)})
                assertFalse(OptionalVoxy.supported(version, value(bad)));
        });
    }
}
