package dev.lodsync.client;

import java.lang.reflect.Proxy;
import java.util.Map;
import net.fabricmc.loader.api.metadata.CustomValue;
import org.junit.Test;
import static org.junit.Assert.*;

public class OptionalVoxyTest {
    private static final Map<String,String> RELEASES = Map.of(
            "0.2.11-alpha", "136381a",
            "0.2.12-alpha", "1f993f8",
            "0.2.13-alpha", "3eda859081bfeef786804a92645d4ba8d010ecae",
            "0.2.15-beta", "f5b6a9ab6ebf965b7761f029c08cc0692e046d61",
            "0.2.16-beta", "59b62bee821518e06612e1d5c2c58c487bda761d"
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
        var commit = value(RELEASES.get("0.2.16-beta"));
        for (String version : new String[]{null, "", "0.2.17-beta", "0.2.19-beta", "0.2.18-beta+local"})
            assertFalse(OptionalVoxy.supported(version, commit));
    }

    @Test public void rejectsMissingNonStringAndAlteredCommits() {
        RELEASES.forEach((version, sha) -> {
            assertFalse(OptionalVoxy.supported(version, null));
            assertFalse(OptionalVoxy.supported(version, value(null)));
            for (String bad : new String[]{"", sha.substring(0,sha.length()-1), sha+" ", sha.toUpperCase(), "0".repeat(40)})
                assertFalse(OptionalVoxy.supported(version, value(bad)));
        });
    }
}
