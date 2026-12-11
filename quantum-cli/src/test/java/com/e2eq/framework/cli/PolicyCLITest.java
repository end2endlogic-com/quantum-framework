package com.e2eq.framework.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import java.nio.file.*;
import java.io.*;
import static org.junit.jupiter.api.Assertions.*;

class PolicyCLITest {
    @TempDir Path temp;
    @Test void exitCodeAndAllFindings() throws Exception {
        Files.writeString(temp.resolve("manifest.yaml"), "seedPack: test\nversion: 1.0.0\ndatasets:\n  - collection: policy\n    file: policies.json\n    naturalKey: [refName]\n");
        Path data = temp.resolve("policies.json");
        Files.writeString(data, "[{\"refName\":\"rules\",\"applicationId\":\"app\",\"realmRefName\":\"*\"}]");
        StringWriter output = new StringWriter();
        CommandLine cli = new CommandLine(new PolicyCLI()).setOut(new PrintWriter(output));
        assertEquals(1, cli.execute("lint", temp.toString()));
        assertTrue(output.toString().contains("BASELINE_MISSING"));
        Files.writeString(data, "[]"); assertEquals(0, cli.execute("lint", temp.toString()));
        assertNotEquals(0, cli.execute("lint", temp.resolve("absent").toString()));
    }
    @Test void packagedCommandReachesLintWithoutTokenCredentials() throws Exception {
        assertEquals(0, new CommandLine(new ServiceTokenCLI()).execute("policy", "lint", "--help"));
    }
}
