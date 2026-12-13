# Reproducible sensitivity evaluation

Run after `mvn test` (PowerShell):

```powershell
java -cp "target/classes;target/test-classes" dev.casesignal.robustness.EvaluationSweep eval/sensitivity.csv
```

On Linux/macOS replace the classpath separator `;` with `:`.

The report covers 20 deterministic seeds, three fixed cosine thresholds (0.20, 0.35, 0.50), and all three detectors. Each input has 100 cases with ground truth stored separately from the detector input. Thresholds alter text and hybrid strategies; the structured baseline has no text threshold and its repeated rows are a control.

## Counting rules

For an intentionally conservative global measure, a case is predicted positive if **any** proposed incident includes it. The only positive ground-truth class is the labelled checkout outage. Other labels are negatives. A proposed cluster of unrelated billing cases contributes false positives even if it forms its own incident. This makes background-cluster workload visible rather than removing it through majority matching.

- `tp`: outage cases proposed in any cluster; `fn`: outage cases never proposed.
- `fp`: unrelated cases proposed in any cluster; `tn`: unrelated cases never proposed.
- Precision = TP / (TP + FP), recall = TP / (TP + FN), false-positive rate = FP / (FP + TN).
- Cases are deduplicated across proposals before counting. Empty denominators produce empty CSV cells (N/A).
- Detection delay starts at the first outage event and ends at the earliest proposal whose majority label is the outage. It is event-time delay, not CPU or network latency. No such proposal produces an empty cell.

The console's per-outage metrics may additionally score the majority-matched incident. Those have a different denominator and should be read with false-incident counts; they are not interchangeable with the global rates here.

## Interpretation limits

Seed changes vary timing, wording selection and customer identities within one hand-authored template family. They do not create independent, held-out real-world data. This report is a reproducible sensitivity exercise, not evidence of production accuracy or business savings. Similarity scores are not calibrated probabilities. The hybrid method conservatively excludes explicit different error codes, so it can miss outage reports with a variant code; inspect recall alongside false positives.
