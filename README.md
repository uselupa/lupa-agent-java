<p align="center">
  <a href="https://github.com/uselupa/lupa">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/uselupa/lupa/main/docs/brand/lupa-wordmark-dark.svg">
      <img alt="Lupa" src="https://raw.githubusercontent.com/uselupa/lupa/main/docs/brand/lupa-wordmark-light.svg" height="56">
    </picture>
  </a>
</p>

<h1 align="center">Lupa — Java agent</h1>

<p align="center">
  <a href="https://github.com/uselupa/lupa-agent-java/actions/workflows/cicd.yml"><img alt="CI/CD" src="https://github.com/uselupa/lupa-agent-java/actions/workflows/cicd.yml/badge.svg?event=push"></a>
  <a href="LICENSE"><img alt="License: Apache 2.0" src="https://img.shields.io/badge/license-Apache%202.0-FF6B4A?style=flat-square"></a>
  <a href="https://github.com/uselupa/lupa-agent-java/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/uselupa/lupa-agent-java?style=flat-square&color=1C0F23&label=release"></a>
  <a href="https://github.com/uselupa/lupa"><img alt="Part of Lupa" src="https://img.shields.io/badge/part%20of-Lupa-FFC857?style=flat-square"></a>
</p>

<p align="center"><i>Part of <a href="https://github.com/uselupa/lupa"><b>Lupa</b></a> — watch any line of a running program. No redeploy. No restart.</i></p>

---

The Java agent and its command line tool: it adds log points and exception watches to running Java code without a restart or redeploy. The shaded jar relocates its own copy of ASM to `dev.lupa.shaded.asm` so it cannot clash with the application. `bin/lupa` is the launcher that starts a Java or Python program with the agent attached. Artifact: `dev.lupa:lupa-agent:0.42.0`.

Build (needs [lupa-protocol](https://github.com/uselupa/lupa-protocol) installed first: `mvn -B install` there):

    mvn -B verify

The jar lands in `target/lupa-agent.jar`. `src/build/java/dev/lupa/build/Relocate.java` is used by the JDK-only quick build in the [lupa](https://github.com/uselupa/lupa) repository (`scripts/build.sh`), not by Maven.

Part of [Lupa](https://github.com/uselupa/lupa).

---

<p align="center">
  <a href="https://github.com/uselupa/lupa">Lupa</a> ·
  <a href="https://github.com/uselupa/.github/blob/main/CONTRIBUTING.md">Contributing</a> ·
  <a href="https://github.com/uselupa/.github/blob/main/SECURITY.md">Security</a> ·
  <a href="https://github.com/uselupa/.github/blob/main/CODE_OF_CONDUCT.md">Code of conduct</a> ·
  <a href="LICENSE">Apache 2.0</a>
</p>
