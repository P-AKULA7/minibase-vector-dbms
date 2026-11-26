#!/usr/bin/env python3
"""Five reproducible MiniBase experiment sets, with an independent Python oracle.

Python 3.9+, standard library only. Run from the repository root; see README.md.
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
import os
import platform
import random
import statistics
import subprocess
import sys
import time
import uuid
from array import array
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path


PROFILES = {
    "quick": dict(sizes=[300, 1000, 2500], fixed_n=1000, left_n=200,
                  queries=2, repeats=1, h_values=[2, 4, 6], layers=[1, 3],
                  seeds=[510, 911], buffers=[8, 32, 128], outer_k=[3, 10]),
    "standard": dict(sizes=[1000, 10000, 50000], fixed_n=10000, left_n=1000,
                     queries=5, repeats=3, h_values=[2, 4, 6], layers=[1, 3, 5],
                     seeds=[510, 911, 2026], buffers=[8, 16, 32, 64, 128, 512],
                     outer_k=[5, 20]),
}
DEFAULT_H, DEFAULT_L, DEFAULT_SEED, DEFAULT_FRAMES = 4, 3, 510, 32
BUILD_FRAMES, PAGE_BYTES, BUCKET_WIDTH = 512, 4096, 10000

FIELDS = [
    "set", "profile", "distribution", "n", "left_n", "right_n", "data_seed",
    "h", "layers", "hash_seed", "bucket_width", "candidate_multiplier", "buffer_pages", "page_bytes",
    "cache", "operation", "query_kind", "mode", "stage", "query_id", "repeat",
    "k", "radius", "selectivity", "outer_k", "update_fraction", "update_rows",
    "rows", "expected_rows", "reads", "writes", "io_total", "elapsed_ms",
    "index_pages", "index_bytes", "allocated_before", "allocated_after", "allocated_delta",
    "candidates", "prefix_depth", "initial_runs", "merge_passes", "warmups",
    "recall", "precision", "ordered_exact", "duplicates", "checked", "log_file",
]
GROUP_FIELDS = [
    "set", "profile", "distribution", "n", "left_n", "right_n", "data_seed",
    "h", "layers", "hash_seed", "bucket_width", "candidate_multiplier", "buffer_pages", "page_bytes",
    "cache", "operation", "query_kind", "mode", "stage", "k", "selectivity",
    "outer_k", "update_fraction", "update_rows",
]


@dataclass
class Dataset:
    rows: dict
    path: Path
    distribution: str


def squared(left, right):
    """Independent unbounded-integer oracle; never calls the Java vector helpers."""
    return sum((int(a) - int(b)) ** 2 for a, b in zip(left, right))


def rank(rows, target):
    return sorted((squared(vector, target), record_id) for record_id, vector in rows.items())


def radius_at(scores, fraction):
    position = max(0, min(len(scores) - 1, math.ceil(len(scores) * fraction) - 1))
    distance = scores[position][0]
    radius = math.isqrt(distance)
    return radius if radius * radius == distance else radius + 1


def validate_search(rows, target, scores, kind, bound, mode, returned):
    ids = [entry[0] for entry in returned]
    if any(len(entry) != 1 for entry in returned):
        raise AssertionError("Search returned malformed ID rows")
    if len(ids) != len(set(ids)):
        raise AssertionError("A search returned duplicate IDs")
    if any(record_id not in rows for record_id in ids):
        raise AssertionError("A search returned a missing/stale ID")
    if kind == "NN":
        expected = [record_id for _, record_id in (scores if bound == 0 else scores[:bound])]
        actual_order = [(squared(rows[i], target), i) for i in ids]
        if actual_order != sorted(actual_order):
            raise AssertionError("NN output is not ordered by exact distance then record ID")
        if len(ids) != len(expected):
            raise AssertionError("NN returned the wrong number of rows")
    else:
        expected = [record_id for distance, record_id in scores if distance <= bound * bound]
    expected_set, actual_set = set(expected), set(ids)
    overlap = len(expected_set & actual_set)
    recall = overlap / len(expected_set) if expected_set else 1.0
    precision = overlap / len(actual_set) if actual_set else (1.0 if not expected_set else 0.0)
    if kind == "Range" or mode == "N" or bound == 0:
        if expected_set != actual_set or (kind == "NN" and ids != expected):
            raise AssertionError("An exact query disagrees with the independent oracle")
    return dict(expected_rows=len(expected), recall=recall, precision=precision,
                ordered_exact=(ids == expected) if kind == "NN" else "",
                duplicates=0, checked=True)


class Runner:
    def __init__(self, args):
        self.args = args
        self.repo = Path(__file__).resolve().parents[1]
        self.classes = self.repo / "javaminibase" / "out"
        self.profile = dict(PROFILES[args.profile])
        for name in ("queries", "repeats"):
            value = getattr(args, name)
            if value is not None:
                self.profile[name] = value
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        self.out = (Path(args.output).resolve() if args.output else
                    self.repo / "experiments" / "results" / ("set" + args.set + "_" + args.profile + "_" + stamp + "_" + uuid.uuid4().hex[:6]))
        if self.out.exists():
            raise ValueError("Output directory already exists; choose a new directory to preserve earlier results")
        if not (self.classes / "commands" / "ExperimentBench.class").is_file():
            raise ValueError("Build the project first: cd javaminibase, then ./build.sh")
        self.out.mkdir(parents=True)
        for directory in ("inputs", "targets", "logs", "work"):
            (self.out / directory).mkdir()
        self.raw = (self.out / "raw.csv").open("w", encoding="utf-8", newline="")
        self.writer = csv.DictWriter(self.raw, FIELDS, extrasaction="ignore")
        self.writer.writeheader()
        self.records = []
        self.datasets, self.targets, self.score_cache = {}, {}, {}
        self.sequence = 0
        self.centers = [array("h", [random.Random(args.data_seed + 83 + cluster * 1009 + d * 31).randint(-6500, 6500)
                                     for d in range(100)]) for cluster in range(4)]
        self.metadata = dict(started_utc=datetime.now(timezone.utc).isoformat(),
                             profile=args.profile, selected_set=args.set, configuration=self.profile,
                             data_seed=args.data_seed, python=sys.version, platform=platform.platform(),
                             cpu_count=os.cpu_count(), build_frames=BUILD_FRAMES,
                             query_frames=DEFAULT_FRAMES, java_heap=args.heap,
                             candidate_multiplier=args.candidate_multiplier,
                             inputs={}, source_sha256=self.source_hashes())
        try:
            revision = subprocess.run(["git", "rev-parse", "HEAD"], cwd=self.repo,
                                      text=True, capture_output=True, timeout=5)
            self.metadata["git_commit"] = revision.stdout.strip() if revision.returncode == 0 else None
            dirty = subprocess.run(["git", "status", "--porcelain"], cwd=self.repo,
                                   text=True, capture_output=True, timeout=5)
            self.metadata["git_dirty"] = bool(dirty.stdout.strip()) if dirty.returncode == 0 else None
        except (OSError, subprocess.TimeoutExpired):
            self.metadata["git_commit"] = None
        info, _, _ = self.java("info")
        if info.get("page_bytes") != PAGE_BYTES or info.get("page_array_bytes") != PAGE_BYTES:
            raise ValueError("Apply MiniBase_Code_Fixes and rebuild: these experiments use 4096-byte pages")
        self.metadata["engine"] = info
        self.save_metadata()

    def source_hashes(self):
        files = sorted((self.repo / "javaminibase" / "src").rglob("*.java"))
        files.append(Path(__file__).resolve())
        return {str(p.relative_to(self.repo)): hashlib.sha256(p.read_bytes()).hexdigest()
                for p in files if "javadoc" not in str(p) and "sm_join_assign_src" not in str(p)}

    def save_metadata(self):
        (self.out / "metadata.json").write_text(json.dumps(self.metadata, indent=2) + "\n", encoding="utf-8")

    def java(self, *args):
        self.sequence += 1
        log = self.out / "logs" / ("%05d_%s.log" % (self.sequence, args[0]))
        command = [self.args.java, "-Xmx" + self.args.heap, "-Dfile.encoding=UTF-8",
                   "-Dminibase.lsh.candidates.per.result=" + str(self.args.candidate_multiplier),
                   "-cp", str(self.classes), "commands.ExperimentBench", *map(str, args)]
        start = time.monotonic()
        try:
            child = subprocess.run(command, cwd=self.repo, text=True, encoding="utf-8",
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=self.args.timeout)
        except subprocess.TimeoutExpired as error:
            value = error.stdout or b""
            log.write_text(value.decode("utf-8", "replace") if isinstance(value, bytes) else value, encoding="utf-8")
            raise RuntimeError("Java timed out; see " + str(log)) from error
        log.write_text(child.stdout, encoding="utf-8")
        if child.returncode:
            raise RuntimeError("Java failed; see " + str(log) + "\n" + child.stdout[-2200:])
        metrics, returned = [], []
        for line in child.stdout.splitlines():
            if line.startswith("BENCH\t"):
                metrics.append(json.loads(line.split("\t", 1)[1]))
            elif line.startswith("RESULT\t"):
                returned.append(tuple(map(int, line.split("\t")[1:])))
        if len(metrics) != 1:
            raise RuntimeError("Expected one measurement record; see " + str(log))
        result = metrics[0]
        result["process_seconds"] = time.monotonic() - start
        if args[0] in ("query", "join") and len(returned) != result["rows"]:
            raise AssertionError("Result-ID count does not match the Java row count")
        return result, returned, str(log.relative_to(self.out))

    def record(self, set_number, context, metrics, log, quality=None):
        entry = dict(set=set_number, profile=self.args.profile, data_seed=self.args.data_seed,
                     bucket_width=BUCKET_WIDTH, candidate_multiplier=self.args.candidate_multiplier,
                     checked=True, **context)
        entry.update(metrics)
        if quality:
            entry.update(quality)
        entry["log_file"] = log
        self.records.append(entry)
        self.writer.writerow(entry)
        self.raw.flush()

    def vector(self, rng, distribution):
        if distribution == "uniform":
            return array("h", (rng.randint(-10000, 10000) for _ in range(100)))
        center = self.centers[rng.randrange(len(self.centers))]
        return array("h", (max(-10000, min(10000, int(round(value + rng.gauss(0, 600))))) for value in center))

    def write_data(self, path, rows):
        with path.open("w", encoding="utf-8") as stream:
            stream.write("2\n1 4\n")
            for record_id, vector in rows.items():
                stream.write(str(record_id) + "\n" + " ".join(map(str, vector)) + "\n")
        self.metadata["inputs"][str(path.relative_to(self.out))] = hashlib.sha256(path.read_bytes()).hexdigest()

    def dataset(self, n, distribution, salt=0):
        key = (n, distribution, salt)
        if key not in self.datasets:
            rng = random.Random(self.args.data_seed + salt + (10000 if distribution == "clustered" else 0))
            rows = {i: self.vector(rng, distribution) for i in range(1, n + 1)}
            path = self.out / "inputs" / ("%s_%d_%d.txt" % (distribution, n, salt))
            self.write_data(path, rows)
            self.datasets[key] = Dataset(rows, path, distribution)
        return self.datasets[key]

    def query_targets(self, distribution):
        if distribution not in self.targets:
            rng = random.Random(self.args.data_seed + 80000 + (10000 if distribution == "clustered" else 0))
            targets = []
            for query in range(self.profile["queries"]):
                vector = self.vector(rng, distribution)
                path = self.out / "targets" / (distribution + "_" + str(query) + ".txt")
                path.write_text(" ".join(map(str, vector)) + "\n", encoding="utf-8")
                self.metadata["inputs"][str(path.relative_to(self.out))] = hashlib.sha256(path.read_bytes()).hexdigest()
                targets.append((vector, path))
            self.targets[distribution] = targets
        return self.targets[distribution]

    def scores(self, data, target, query):
        key = (id(data), query)
        if key not in self.score_cache:
            self.score_cache[key] = rank(data.rows, target)
        return self.score_cache[key]

    def db_path(self, name):
        path = self.out / "work" / (name + ".db")
        if path.exists():
            raise ValueError("Refusing to overwrite a benchmark database: " + str(path))
        return path

    def dispose(self, db):
        if not self.args.keep_databases:
            db.unlink(missing_ok=True)

    def load(self, set_number, data, db, relation="Points", context=None, capacity_n=None):
        context = dict(context or {}, distribution=data.distribution, n=len(data.rows))
        capacity = max(10000, 1024 + (capacity_n or len(data.rows)) * 18)
        metrics, _, log = self.java("load", db, BUILD_FRAMES, relation, data.path, capacity)
        if metrics["rows"] != len(data.rows):
            raise AssertionError("Loader inserted the wrong number of rows")
        self.record(set_number, context, metrics, log, dict(expected_rows=len(data.rows)))

    def index(self, set_number, data, db, h=DEFAULT_H, layers=DEFAULT_L, seed=DEFAULT_SEED,
              relation="Points", registered=False, context=None):
        mode = "registered" if registered else "direct"
        metrics, _, log = self.java("index", db, BUILD_FRAMES, relation, h, layers, seed, mode, BUCKET_WIDTH)
        if metrics["rows"] != len(data.rows) or metrics["allocated_delta"] <= 0:
            raise AssertionError("Index build has an invalid row count or allocated footprint")
        size = metrics["allocated_delta"]
        row_context = dict(context or {}, distribution=data.distribution, n=len(data.rows),
                           mode="H", index_pages=size, index_bytes=size * PAGE_BYTES)
        self.record(set_number, row_context, metrics, log, dict(expected_rows=len(data.rows)))
        return size

    def searches(self, set_number, data, db, *, kinds=("NN", "Range"), k=10, selectivity=0.05,
                 frames=DEFAULT_FRAMES, caches=("cold",), h=DEFAULT_H, layers=DEFAULT_L,
                 seed=DEFAULT_SEED, relation="Points", registered=False, modes=("N", "H"),
                 stage="", context=None):
        for query, (target, path) in enumerate(self.query_targets(data.distribution)):
            scores = self.scores(data, target, query)
            for kind in kinds:
                bound = k if kind == "NN" else radius_at(scores, selectivity)
                for cache in caches:
                    warmups = 0 if cache == "cold" else 1
                    for repeat in range(self.profile["repeats"]):
                        order = modes if (query + repeat) % 2 == 0 else tuple(reversed(modes))
                        for mode in order:
                            metrics, returned, log = self.java("query", db, frames, relation, kind, mode,
                                                              path, bound, warmups, "registered" if registered else "direct")
                            quality = validate_search(data.rows, target, scores, kind, bound, mode, returned)
                            trial = dict(context or {}, distribution=data.distribution, n=len(data.rows),
                                         h=h if mode == "H" else "", layers=layers if mode == "H" else "",
                                         hash_seed=seed if mode == "H" else "", cache=cache, query_kind=kind,
                                         mode=mode, stage=stage, query_id=query, repeat=repeat,
                                         k=bound if kind == "NN" else "", radius=bound if kind == "Range" else "",
                                         selectivity=selectivity if kind == "Range" else "")
                            self.record(set_number, trial, metrics, log, quality)

    def set1(self):
        for distribution in ("uniform", "clustered"):
            for n in self.profile["sizes"]:
                print("Set 1: %s, N=%d" % (distribution, n), flush=True)
                data = self.dataset(n, distribution)
                db = self.db_path("scale_%s_%d" % (distribution, n))
                self.load(1, data, db)
                self.index(1, data, db)
                self.searches(1, data, db)
                self.dispose(db)

    def set2(self):
        data = self.dataset(self.profile["fixed_n"], "clustered")
        db = self.db_path("configuration")
        self.load(2, data, db)
        self.searches(2, data, db, kinds=("NN",), modes=("N",))
        for seed in self.profile["seeds"]:
            for h in self.profile["h_values"]:
                for layers in self.profile["layers"]:
                    print("Set 2: h=%d, L=%d, seed=%d" % (h, layers, seed), flush=True)
                    self.index(2, data, db, h, layers, seed)
                    self.searches(2, data, db, kinds=("NN",), modes=("H",), h=h, layers=layers, seed=seed)
        self.dispose(db)

    def set3(self):
        for distribution in ("uniform", "clustered"):
            data = self.dataset(self.profile["fixed_n"], distribution)
            db = self.db_path("selectivity_" + distribution)
            self.load(3, data, db)
            self.index(3, data, db)
            for k in (1, 10, 50, 100):
                print("Set 3: %s, K=%d" % (distribution, k), flush=True)
                self.searches(3, data, db, kinds=("NN",), k=k)
            for fraction in (0.01, 0.05, 0.20, 0.50):
                print("Set 3: %s, range selectivity target=%g" % (distribution, fraction), flush=True)
                self.searches(3, data, db, kinds=("Range",), selectivity=fraction)
            self.dispose(db)

    def set4(self):
        data = self.dataset(self.profile["fixed_n"], "clustered")
        db = self.db_path("buffers")
        self.load(4, data, db)
        self.index(4, data, db)
        for frames in self.profile["buffers"]:
            print("Set 4: B=%d, cold and warm MiniBase buffers" % frames, flush=True)
            self.searches(4, data, db, frames=frames, caches=("cold", "warm"))
        self.dispose(db)

    def set5(self):
        n = self.profile["fixed_n"]
        right = self.dataset(n, "clustered")
        left = self.dataset(self.profile["left_n"], "clustered", salt=30000)
        db = self.db_path("joins")
        join_context = dict(left_n=len(left.rows), right_n=len(right.rows), stage="joins")
        self.load(5, left, db, "Left", join_context, n + len(left.rows))
        self.load(5, right, db, "Right", join_context)
        self.index(5, right, db, relation="Right", registered=True, context=join_context)
        for k in self.profile["outer_k"]:
            print("Set 5: exact outer top-%d, inner N versus H" % k, flush=True)
            for query, (target, path) in enumerate(self.query_targets("clustered")):
                scores = self.scores(left, target, query)
                outer = [record_id for _, record_id in scores[:k]]
                # A shared radius, selected independently of the Java implementation.
                radius = radius_at(self.scores(right, target, query), 0.05)
                expected = {(first, second) for first in outer for second, vector in right.rows.items()
                            if squared(left.rows[first], vector) <= radius * radius}
                for repeat in range(self.profile["repeats"]):
                    for mode in (("N", "H") if (query + repeat) % 2 == 0 else ("H", "N")):
                        metrics, returned, log = self.java("join", db, DEFAULT_FRAMES, "Left", "Right", path,
                                                          k, radius, mode, 0, "registered")
                        if len(returned) != len(set(returned)) or set(returned) != expected:
                            raise AssertionError("Join pairs disagree with the independent oracle")
                        context = dict(join_context, distribution="clustered", n=n, query_kind="DJOIN",
                                       mode=mode, outer_k=k, radius=radius, query_id=query, repeat=repeat,
                                       cache="cold", h=DEFAULT_H if mode == "H" else "",
                                       layers=DEFAULT_L if mode == "H" else "",
                                       hash_seed=DEFAULT_SEED if mode == "H" else "")
                        self.record(5, context, metrics, log, dict(expected_rows=len(expected), recall=1.0,
                                                                precision=1.0, duplicates=0, checked=True))
        self.dispose(db)
        self.maintenance(right)

    def maintenance(self, original):
        n = len(original.rows)
        for fraction in (0.01, 0.05):
            batch = max(2, int(round(n * fraction)))
            rng = random.Random(self.args.data_seed + 55000 + batch)
            additions = {n + i: self.vector(rng, "clustered") for i in range(1, batch + 1)}
            insert_path = self.out / "inputs" / ("insert_%d.txt" % batch)
            self.write_data(insert_path, additions)
            delete_ids = list(range(1, batch // 2 + 1)) + list(additions)[:batch - batch // 2]
            delete_path = self.out / "inputs" / ("delete_%d.txt" % batch)
            delete_path.write_text("2\n1 4\n" + "".join("1 %d\n" % i for i in delete_ids), encoding="utf-8")
            self.metadata["inputs"][str(delete_path.relative_to(self.out))] = hashlib.sha256(delete_path.read_bytes()).hexdigest()
            for repeat in range(self.profile["repeats"]):
                order = ("N", "H") if repeat % 2 == 0 else ("H", "N")
                for mode in order:
                    print("Set 5: %s maintenance, %d inserts/deletes, repetition %d" % (mode, batch, repeat + 1), flush=True)
                    context = dict(mode=mode, repeat=repeat, update_fraction=fraction, update_rows=batch,
                                   h=DEFAULT_H if mode == "H" else "", layers=DEFAULT_L if mode == "H" else "",
                                   hash_seed=DEFAULT_SEED if mode == "H" else "", stage="maintenance")
                    db = self.db_path("maintenance_%d_%d_%s" % (batch, repeat, mode))
                    self.load(5, original, db, context=context, capacity_n=n + batch)
                    if mode == "H":
                        self.index(5, original, db, registered=True, context=context)
                    metrics, _, log = self.java("insert", db, BUILD_FRAMES, "Points", insert_path)
                    if metrics["rows"] != batch:
                        raise AssertionError("Wrong batch insert count")
                    self.record(5, dict(context, distribution="clustered", n=n), metrics, log, dict(expected_rows=batch))
                    inserted_rows = dict(original.rows)
                    inserted_rows.update(additions)
                    inserted = Dataset(inserted_rows, original.path, "clustered")
                    self.post_update(inserted, db, mode, "after_insert", context)
                    metrics, _, log = self.java("delete", db, BUILD_FRAMES, "Points", delete_path)
                    if metrics["rows"] != batch:
                        raise AssertionError("Wrong batch delete count")
                    self.record(5, dict(context, distribution="clustered", n=n + batch), metrics, log, dict(expected_rows=batch))
                    deleted_rows = dict(inserted.rows)
                    for record_id in delete_ids:
                        del deleted_rows[record_id]
                    deleted = Dataset(deleted_rows, original.path, "clustered")
                    self.post_update(deleted, db, mode, "after_delete", context)
                    self.dispose(db)
                    # These oracle views are not reused after this update trial.
                    self.score_cache = {key: value for key, value in self.score_cache.items()
                                        if key[0] not in (id(inserted), id(deleted))}

    def post_update(self, data, db, mode, stage, context):
        # Every invocation reopens the database, checking persistence as well as IDs.
        for query, (target, path) in enumerate(self.query_targets("clustered")):
            scores = rank(data.rows, target)
            for kind, bound in (("NN", 10), ("Range", 200000)):
                metrics, returned, log = self.java("query", db, DEFAULT_FRAMES, "Points", kind, mode,
                                                  path, bound, 0, "registered")
                quality = validate_search(data.rows, target, scores, kind, bound, mode, returned)
                trial = dict(context, distribution="clustered", n=len(data.rows), query_kind=kind,
                             stage=stage, query_id=query, cache="cold", k=bound if kind == "NN" else "",
                             radius=bound if kind == "Range" else "")
                self.record(5, trial, metrics, log, quality)

    def summarize(self):
        groups = {}
        for entry in self.records:
            key = tuple(entry.get(name, "") for name in GROUP_FIELDS)
            groups.setdefault(key, []).append(entry)
        stat_fields = []
        for name in ("reads", "writes", "io_total", "elapsed_ms", "recall", "precision", "rows", "index_pages"):
            stat_fields += [name + suffix for suffix in ("_median", "_min", "_max", "_p25", "_p75")]
        with (self.out / "summary.csv").open("w", encoding="utf-8", newline="") as stream:
            writer = csv.DictWriter(stream, GROUP_FIELDS + ["trials", "all_checked"] + stat_fields)
            writer.writeheader()
            for key, entries in groups.items():
                row = dict(zip(GROUP_FIELDS, key))
                row.update(trials=len(entries), all_checked=all(entry.get("checked") for entry in entries))
                for name in ("reads", "writes", "io_total", "elapsed_ms", "recall", "precision", "rows", "index_pages"):
                    values = sorted(float(entry[name]) for entry in entries if isinstance(entry.get(name), (int, float)))
                    if values:
                        quartiles = statistics.quantiles(values, n=4, method="inclusive") if len(values) > 1 else [values[0]] * 3
                        row.update({name + "_median": statistics.median(values), name + "_min": min(values),
                                    name + "_max": max(values), name + "_p25": quartiles[0], name + "_p75": quartiles[2]})
                writer.writerow(row)

    def run(self):
        print("Output: " + str(self.out), flush=True)
        sets = range(1, 6) if self.args.set == "all" else [int(self.args.set)]
        try:
            for number in sets:
                before = len(self.records)
                getattr(self, "set" + str(number))()
                self.summarize()
                self.save_metadata()
                print("PASS SET %d: %d checked observations" % (number, len(self.records) - before), flush=True)
            self.metadata["finished_utc"] = datetime.now(timezone.utc).isoformat()
            self.metadata["status"] = "passed"
            self.save_metadata()
            print("RESULTS SAVED: " + str(self.out), flush=True)
        except Exception as error:
            self.metadata.update(status="failed", error=str(error))
            self.save_metadata()
            self.summarize()
            raise
        finally:
            self.raw.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--set", required=True, choices=["1", "2", "3", "4", "5", "all"], help="Run one experiment set")
    parser.add_argument("--profile", choices=PROFILES, default="quick", help="quick validates the runner; standard uses proposal-scale data")
    parser.add_argument("--queries", type=int, help="Independent targets per distribution (profile default otherwise)")
    parser.add_argument("--repeats", type=int, help="Measured repetitions per target (profile default otherwise)")
    parser.add_argument("--data-seed", type=int, default=20261110)
    parser.add_argument("--output", help="New output directory; existing directories are never overwritten")
    parser.add_argument("--java", default="java", help="Java executable")
    parser.add_argument("--heap", default="512m", help="Per-JVM heap limit; recorded in metadata")
    parser.add_argument("--candidate-multiplier", type=int, default=4,
                        help="Target NN candidates as a multiple of K (default: 4)")
    parser.add_argument("--timeout", type=int, default=600, help="Timeout in seconds per Java operation")
    parser.add_argument("--keep-databases", action="store_true", help="Retain generated sparse database files for inspection")
    args = parser.parse_args()
    if any(value is not None and value < 1 for value in (args.queries, args.repeats)) \
            or args.timeout < 1 or args.candidate_multiplier < 1:
        parser.error("queries, repeats, timeout, and candidate multiplier must be positive")
    try:
        Runner(args).run()
    except Exception as error:
        print("EXPERIMENT FAILED: " + str(error), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
