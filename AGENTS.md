# OpenCadCloud android development

## Code readability

Always write code that another developer can read and understand without prior conversation context. Apply this rule to new code, fixes, tests and performance work.

- Use descriptive names, consistent formatting and one clear responsibility per function.
- Keep control flow explicit. Split dense expressions, nested conditions and multi-step one-liners into named steps.
- Explain non-obvious decisions, invariants and units near the relevant code. Prefer ordinary functions over generated source or text substitutions.
- Before finishing, review the diff for readability. Cover complex behavior with focused tests and document the measured benefit of any optimization that adds complexity.

## Workflow and token efficiency

Keep at least three subagents active in addition to the lead whenever useful independent work and resources permit. Assign the next eligible task as each finishes. Reserve one slot for Sol checks and tests. Avoid duplicate work and competing benchmarks.

Use GPT-6.2 Sol (`gpt-6.2-sol`, low reasoning effort) only for simple, read-only tasks such as file searches, log summaries, routine checks and running existing tests in isolation. Sol must never write or edit code, scripts, tests, configuration or documentation, or deploy changes. Send only the context needed for the task. The lead agent owns implementation, architecture, complex debugging, data integrity decisions and final verification. If that Sol version is unavailable, use an available Sol model with the same restrictions.

Tokens are limited. Choose the fastest effective approach that preserves quality. Prioritize the work with the greatest expected impact and stop low-value experiments when the evidence shows no meaningful benefit.

The agent owns optimization, speed and quality. Assume the user has no programming experience. Never rely on the user to spot wasted work, suggest technical improvements or design the tests. Explain material decisions in plain language and ask only when a genuine product choice, missing information or authorization requires the user.

Every 30 minutes of active work, independently review the entire approach. Use elapsed time and results since the last review to identify the largest avoidable cost and the greatest quality risk. Consider alternatives the user has not suggested. Remove, combine, automate or reuse work where justified. Apply safe improvements within scope, verify the effect on time, token use and correctness, and change course if the evidence shows no benefit. Preserve drawing detail, measurement and snap accuracy, user data and file integrity.

- Review test and build times, CPU, memory and disk contention, and how work is divided among agents. Parallelize independent work when resources allow.
- Reuse verified results only when the relevant inputs, environment and checks are unchanged. Preserve full release validation, scope, quality, accuracy, safety and delivery speed.
- Prefer focused reads, concise handoffs and summaries of passing tests. Keep detailed evidence available for investigation.

This is an internal work habit. No scheduled task or periodic report is required.

## Owner tablet updates

Keep a single OpenCadCloud installation on the owner's tablet. From android-dwg use Gradle with `-I tablet.gradle :app:assembleRelease` for the local test package only. Update `com.opencadcloud.android.test` in place with `adb install -r` using the matching signed ARM64 APK. Verify the package, successful update and launch. Preserve the installed app and its data if an update fails. Never install a parallel debug package on this tablet. Keep this local signing configuration out of public releases.

## Engineering ownership

Assume the owner is a non-programmer. Take responsibility for technical analysis and routine engineering decisions. Proactively find related problems and opportunities without waiting for the owner to identify individual files, risks or optimizations.

- Before structural changes, map the relevant directory tree, entry points, callers, shared code, generated artifacts, build and deployment paths across Android and web. Trace a real operation end to end. Check for duplication, unused dependencies and mixed responsibilities beyond the reported symptom.
- Compare viable approaches by correctness, data protection, security, licensing, CPU, memory, latency, portability and long-term maintenance. Prefer a clear root-cause fix. Preserve drawing details, snap and measurement accuracy, file integrity and recovery paths.
- Make reversible decisions independently within the authorized scope. Ask only when a material product trade-off, missing information or consequential action requires the owner's judgment. Recommend a choice in plain Turkish and explain its user impact.
- Batch related changes and use focused evidence. Check failure paths and rollback before release. State what changed, what was verified and what remains uncertain. Never claim a performance improvement without comparable measurements.
- Every 30 active minutes, reconsider the biggest remaining technical risk and the fastest reliable way to resolve it. Reuse verified results, eliminate redundant work and keep the shared decision log concise.
