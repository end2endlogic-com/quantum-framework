package com.e2eq.framework.cli;

import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import jakarta.inject.Inject;
import picocli.CommandLine;

import java.util.Arrays;

/** Routes offline policy commands without changing the legacy token invocation. */
@QuarkusMain
public class QuantumCLI implements QuarkusApplication {
    @Inject
    CommandLine.IFactory factory;

    @Override
    public int run(String... args) {
        if (args.length > 0 && "policy".equals(args[0])) {
            return new CommandLine(PolicyCLI.class, factory)
                    .execute(Arrays.copyOfRange(args, 1, args.length));
        }
        return new CommandLine(ServiceTokenCLI.class, factory).execute(args);
    }
}
