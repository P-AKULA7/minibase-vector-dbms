import csv
from pathlib import Path
from statistics import median


RESULTS = Path(__file__).resolve().parent / "results" / "candidates"


def summarize(label, rows):
    fields = ("recall", "reads", "writes", "elapsed_ms", "candidates")
    values = []
    for field in fields:
        numbers = [float(row[field]) for row in rows]
        values.append(f"{median(numbers):.2f}")
    print(",".join([label] + values))


def main():
    exact_rows = []
    indexed_groups = []

    for multiplier in (2, 4, 8, 16):
        path = RESULTS / f"candidate_std_m{multiplier}" / "raw.csv"

        with path.open(encoding="utf-8", newline="") as stream:
            rows = [
                row
                for row in csv.DictReader(stream)
                if row["operation"] == "query"
                and row["query_kind"] == "NN"
            ]

        if len(rows) != 240:
            raise ValueError(f"Expected 240 NN observations in {path}")

        if any(row["checked"] != "True" for row in rows):
            raise ValueError(f"Unchecked observation in {path}")

        exact_rows.extend(row for row in rows if row["mode"] == "N")
        indexed = [row for row in rows if row["mode"] == "H"]
        indexed_groups.append((f"{multiplier}K", indexed))

    print("Method,Recall,Reads,Writes,Time_ms,Candidates")
    summarize("Exact", exact_rows)

    for label, rows in indexed_groups:
        summarize(label, rows)


if __name__ == "__main__":
    main()