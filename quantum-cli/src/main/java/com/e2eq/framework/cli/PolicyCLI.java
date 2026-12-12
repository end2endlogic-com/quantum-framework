package com.e2eq.framework.cli;

import com.e2eq.framework.model.security.PolicyFinding;
import com.e2eq.framework.service.seed.PolicySeedLint;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;
import java.nio.file.Path;
import java.util.concurrent.Callable;

/** Can also run directly without booting Quarkus or connecting to a policy store. */
@Command(name = "policy", mixinStandardHelpOptions = true, subcommands = PolicyCLI.Lint.class)
public class PolicyCLI {
    public static void main(String[] args) { System.exit(new CommandLine(new PolicyCLI()).execute(args)); }

    @Command(name = "lint", mixinStandardHelpOptions = true, exitCodeOnExecutionException = 2, description = "Lint policy datasets in seed packs")
    public static class Lint implements Callable<Integer> {
        @Parameters(index = "0", description = "Seed pack directory") Path directory;
        @Spec CommandLine.Model.CommandSpec spec;
        @Override public Integer call() throws Exception {
            var findings = PolicySeedLint.lint(directory);
            findings.forEach(spec.commandLine().getOut()::println);
            return findings.stream().anyMatch(f -> f.level() == PolicyFinding.Level.ERROR) ? 1 : 0;
        }
    }
}
