# Slow, janky or growing memory

Measure before you change anything, and again in the same way after. Development builds are slower than release builds, so
compare runs with each other and not with a target.

| Question | Tool |
|---|---|
| Is it JavaScript or the UI thread? | `rn_performance` monitor, while you repeat the action |
| What renders, and why? | `rn_performance` renders |
| Which function takes the time? | `rn_cpu_profile`: action `start`, do it, then `stop` |
| Is launching slow? | `rn_performance` startup |
| Does memory grow? | `rn_memory`, run as a step of `rn_sequence` (`rn_more_tools` gives its arguments) |
| Is the app too big? | `rn_app_size`, in the same way |

- A low JavaScript frame rate with many commits points to renders. With few commits, it points to a function: profile it.
- Fix the component at the top of the list first, then measure again. Do not add `memo` everywhere.
- Report both numbers, and what you did while measuring.
