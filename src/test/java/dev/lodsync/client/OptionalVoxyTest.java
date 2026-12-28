package dev.lodsync.client;

import java.lang.reflect.Proxy;
import java.util.Map;
import net.fabricmc.loader.api.metadata.CustomValue;
import org.junit.Test;
import static org.junit.Assert.*;

public class OptionalVoxyTest {
    private static final Map<String,String> RELEASES = Map.of(
            "0.2.14-alpha", "41dd201d3d676ce697ada40f5a3c13b25845d32b",
            "0.2.15-beta", "76169a0057f2ac4eec73e59d4f8cc4342068fb2a",
            "0.2.16-beta", "c9f50587bebe5dc7260aba9f915b5456f0907411",
            "0.2.18-beta", "4643445ea36efe4069a8839037ce40f435d88766");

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
        var commit = value(RELEASES.get("0.2.18-beta"));
        for (String version : new String[]{null, "", "0.2.17-beta", "0.2.19-beta", "0.2.18-beta+local"})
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
