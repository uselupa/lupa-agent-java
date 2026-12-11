# Lupa — Java agent

The Java agent and its command line tool: it adds log points and exception watches to running Java code without a restart or redeploy. The shaded jar relocates its own copy of ASM to `dev.lupa.shaded.asm` so it cannot clash with the application. `bin/lupa` is the launcher that starts a Java or Python program with the agent attached. Artifact: `dev.lupa:lupa-agent:0.18.0`.

Build (needs [lupa-protocol](https://github.com/lupa-dev/lupa-protocol) installed first: `mvn -B install` there):

    mvn -B verify

The jar lands in `target/lupa-agent.jar`. `src/build/java/dev/lupa/build/Relocate.java` is used by the JDK-only quick build in the [lupa](https://github.com/lupa-dev/lupa) repository (`scripts/build.sh`), not by Maven.

Part of [Lupa](https://github.com/lupa-dev/lupa).
