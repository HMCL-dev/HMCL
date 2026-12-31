# Java Code Style Requirements

These rules apply to all Java code written or modified in this repository.

## Think Before Coding

- State assumptions explicitly before writing code.
- If a requirement is ambiguous (e.g., whether documentation is needed for a specific class), ask rather than guess.
- If a simpler approach exists, say so before implementing.

## Simplicity First

- Do NOT add documentation, annotations, or abstractions beyond what the task requires.
- Do NOT add nullability or immutability annotations speculatively.
- If a change would add more comment lines than code lines, reconsider whether it is necessary.

## Surgical Changes (Mandatory)

Touch only what the task requires. Every changed line must trace directly to the user's request.

- Do NOT "improve" adjacent code, comments, or formatting.
- Do NOT refactor code that is not broken.
- Do NOT retroactively add documentation or annotations to untouched code in the same file.
- Match existing style, even if you would do it differently.
- Remove imports/variables/functions **only if YOUR changes made them unused**.
- Do NOT delete pre-existing dead code; mention it instead.

**Test**: If a reviewer cannot connect a changed line to the original request, revert it.

## Nullability (Recommended, NOT a code-review criterion)

- Annotate `@Nullable` when it clarifies a non-obvious contract.
- `@NotNullByDefault` on new classes is encouraged but not mandatory.
- **Code review must NOT flag missing nullability annotations as blocking.**

## Immutability (Recommended, NOT a code-review criterion)

- Annotate `@Unmodifiable` / `@UnmodifiableView` when immutability is non-obvious.
- **Code review must NOT flag missing immutability annotations as blocking.**

## Documentation (Recommended, NOT a code-review criterion)

- Add documentation **only when behavior, constraints, or side effects are non-obvious**.
- Prefer `///` Markdown-style Javadoc when writing new documentation.
- Do NOT add `@param` / `@return` tags that merely restate the parameter or method name.
- Do NOT add documentation to every class, field, and method indiscriminately.
- **Code review must NOT flag missing documentation as blocking.**