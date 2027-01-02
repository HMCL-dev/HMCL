# Java Coding Guidelines

These recommendations apply to all Java code written or modified in this repository.
**Do not use them as code review criteria.**

## Implementation

- Prefer the simplest change that fully meets the current requirements. Reuse existing code where it fits and keep unrelated refactoring out of scope.
- Introduce an abstraction only when it makes the current code easier to understand or maintain, such as by isolating a dependency or enforcing a shared invariant.
- Avoid wrappers, extension points, and configuration options for hypothetical use cases. Prefer a little duplication when similar code changes for different reasons.

## Tests

- Before adding a test to the suite, identify a plausible regression that existing tests would miss. Keep one-off diagnostics out of the suite.
- Assert observable behavior through stable interfaces so tests survive internal refactoring. For bug fixes, prefer a case that fails before the fix and passes afterward.
- Keep related assertions for one scenario together. When only the inputs and expected results vary, consider parameterized tests. Keep distinct failure modes easy to diagnose.
- Keep routine tests fast, deterministic, and independent of execution order. Prefer controlled inputs and temporary resources over live services, fixed delays, or machine-specific state.

## Nullability

- Every class declared in a newly added Java source file must be annotated with JetBrains Annotations `@NotNullByDefault`.
- When writing or modifying Java code, any type, field, parameter, return value, local variable, or generic type argument that may be `null` must be explicitly annotated with `@Nullable`.
- Nullability in code being written or modified must never be implicit.

## Immutability

- Immutable arrays and collections must be explicitly annotated with JetBrains Annotations `@Unmodifiable` or `@UnmodifiableView` as appropriate.
- For arrays, use type-use syntax such as `String @Unmodifiable []`.

## Documentation

- Every class, field, and method must have documentation.
- Documentation must use `///` Markdown-style Javadoc comments.
- Keep documentation accurate and specific to the actual behavior, constraints, and side effects.
- Add concise implementation comments inside complex logic whenever they materially improve readability or explain non-obvious behavior.
