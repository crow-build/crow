# Crow for VS Code

Connects VS Code to `crow lsp` in Crow projects (folders with `crow.jsonc` or `crow.toml`):

- **Live diagnostics** on unsaved files: Kotlin K2 errors and Crow's `CR1001`–`CR2007` checks.
- **Quick fixes** for `CR1001` and `CR1002`.
- **Completion, hover and go to definition** for Crow modifiers, annotations, routes and your
  project's `@Ui` components and injected bindings. Completion is not type-aware yet: for general
  Kotlin completion, keep a Kotlin extension installed alongside this one.
- **`crow.jsonc` validation** against the bundled schema, offline.
- **Commands:** *Crow: Run with hot reload* (`crow dev`), *Crow: Run tests* (`crow test`),
  *Crow: Check setup* (`crow doctor`), *Crow: Restart language server*.

It finds the CLI at `crow.path`, then `$CROW_HOME/bin/crow`, then `~/.crow/bin/crow`, then `crow` on
`PATH`. The server's log is in the **Crow** output channel (`crow.trace.server` adds the messages).

## Build and try it

```bash
npm install
npm run package          # crow-0.1.0.vsix
code --install-extension crow-0.1.0.vsix
```

## Tests

```bash
npm run typecheck
npm run test:unit        # the CLI and project lookup, plain Node
npm run test:vscode      # real VS Code + crow lsp on a generated project (needs the Crow CLI)
```

`test:vscode` downloads VS Code into `.vscode-test/` and resolves the project's dependencies the
first time, so it needs the network once.
