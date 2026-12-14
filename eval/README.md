# Reproducible sensitivity evaluation

## Separate synthetic holdout

The default live configuration was frozen before writing `data/holdout`: 117 Cases, five labelled incidents and 66 unrelated reports, on a different day with different vocabulary, products and providers. Separate files contain Cases, labels and arrival times; labels never enter detector inputs. The fixture includes late arrivals, overlapping payment providers, missing codes, empty descriptions, hard negatives and a slow incident below the burst threshold.

```powershell
java -cp target/casesignal.jar dev.casesignal.eval.HoldoutBenchmark --data data/holdout --out target/holdout.json
```

The report is bundled at `src/main/resources/evaluation/holdout.json`, displayed by the console, and regenerated in CI. It includes explicit denominators, per-incident latency and recall, overall precision/recall, unrelated linked cases, false links, false incidents, duplicate proposals and pairwise precision/recall. The hybrid finds four of five incidents and 43 of 51 incident cases (84.3%), with zero of 66 unrelated reports linked. All strategies miss the slow subscription trickle; the text comparator also splits payment incidents.

Detection is re-run on each arrival prefix. Latency ends at the arrival that first produces a majority-matched proposal, so late reports genuinely delay detection. Final link metrics use the whole received set. A proposal maps only to a strict majority incident label; every suggestion of an unmapped proposal is a false link. Recall includes all incident cases, including missed incidents. Pairwise metrics compare co-proposed pairs with same-incident ground truth. Empty denominators are null.

This holdout was designed by the same team, contains one day and five incidents, has single-label truth and does not execute persisted review or merge state. It is separate synthetic validation, not independent authorship, confidence calibration or evidence of real-world accuracy. Workflow state has its own engine and browser tests. The availability family mapping was chosen using the development fixture; it was not changed after observing this holdout.

## Development sensitivity sweep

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
