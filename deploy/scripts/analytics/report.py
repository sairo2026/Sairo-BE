#!/usr/bin/env python3
"""Render bucketed analytics from one synthetic or published aggregate snapshot."""

import argparse
import json
import re
import sys
from pathlib import Path


SCHEMA_VERSION = 1
MIN_DISTINCT_OFFICES = 5
MAX_INPUT_BYTES = 16 * 1024

SOURCES = {
    "synthetic": "synthetic_fixture",
    "public": "published_aggregate",
}

OFFICE_CATEGORIES = {
    "offices_by_engagement": ("none", "1_to_4_workflows", "5_or_more_workflows", "unknown"),
    "offices_by_capacity": ("none", "1_to_4_slots", "5_or_more_slots", "unknown"),
    "offices_by_workload": ("none", "1_to_4_open_items", "5_or_more_open_items", "unknown"),
}

CATEGORIES = {
    "inventory_by_region": ("capital_area", "other_regions", "unknown"),
    "inventory_by_property_type": ("housing", "commercial", "land", "other_or_unknown"),
    "inventory_by_size": ("under_60_m2", "60_to_under_85_m2", "85_m2_or_more", "unknown"),
    "inventory_by_sale_price": (
        "under_300m_krw", "300m_to_under_600m_krw", "600m_krw_or_more", "unknown"
    ),
    "inventory_by_jeonse_deposit": (
        "under_100m_krw", "100m_to_under_300m_krw", "300m_krw_or_more", "unknown"
    ),
    "inventory_by_monthly_rent": (
        "under_500k_krw", "500k_to_under_1m_krw", "1m_krw_or_more", "unknown"
    ),
    "inventory_by_monthly_rent_deposit": (
        "under_10m_krw", "10m_to_under_50m_krw", "50m_krw_or_more", "unknown"
    ),
    "visits_by_status": ("requested", "confirmed", "cancelled", "other_or_unknown"),
    "visits_by_lead_time": (
        "under_24_hours", "24_to_under_72_hours", "72_hours_or_more", "unknown"
    ),
    "contracts_by_event": ("contracted", "expiring", "renewed", "unknown"),
    "visits_by_conversion": ("converted", "unconverted", "unknown"),
    **OFFICE_CATEGORIES,
}

REPORT_FIELDS = {"schema_version", "dataset_kind", "source", "reporting_month", "metric", "cells"}
CELL_FIELDS = {"category", "count", "distinct_office_count"}
COUNT_BANDS = ((10, "5-9"), (20, "10-19"), (50, "20-49"), (100, "50-99"))


class InputError(ValueError):
    """An aggregate input did not meet the reporting contract."""


def unique_object(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise InputError("JSON keys must be unique.")
    return result


def count_band(count):
    for upper_bound, label in COUNT_BANDS:
        if count < upper_bound:
            return label
    return "100+"


def build_report(report, dataset_kind):
    if not isinstance(report, dict) or report.keys() != REPORT_FIELDS:
        raise InputError("Expected a single aggregate object with only the required report fields.")
    if type(report["schema_version"]) is not int or report["schema_version"] != SCHEMA_VERSION:
        raise InputError("Unsupported aggregate schema version.")
    if report["dataset_kind"] != dataset_kind or report["source"] != SOURCES[dataset_kind]:
        raise InputError("Input dataset kind and source must match the selected kind.")

    month = report["reporting_month"]
    if not isinstance(month, str) or not re.fullmatch(r"(?!0000)[0-9]{4}-(0[1-9]|1[0-2])", month):
        raise InputError("Reporting month must be an ISO calendar month (YYYY-MM).")

    metric = report["metric"]
    if not isinstance(metric, str) or metric not in CATEGORIES:
        raise InputError("Unsupported metric.")
    categories = CATEGORIES[metric]

    cells = report["cells"]
    if not isinstance(cells, list) or len(cells) != len(categories):
        raise InputError("Include exactly one cell for every category of the metric.")

    published_cells = {}
    for cell in cells:
        if not isinstance(cell, dict) or cell.keys() != CELL_FIELDS:
            raise InputError("Each cell must contain only category, count, and distinct office count.")
        category = cell["category"]
        if not isinstance(category, str) or category not in categories or category in published_cells:
            raise InputError("Cell categories must be unique and allowed for the metric.")
        count = cell["count"]
        offices = cell["distinct_office_count"]
        if type(count) is not int or type(offices) is not int or not 0 <= offices <= count:
            raise InputError("Counts must be non-negative integers with distinct offices at most the cell count.")
        if count and not offices:
            raise InputError("A positive cell count requires at least one contributing office.")
        if metric in OFFICE_CATEGORIES and offices != count:
            raise InputError("An office metric must count each distinct office once in its cell.")

        published_cells[category] = count_band(count) if offices >= MIN_DISTINCT_OFFICES else None

    # Any exact total from a parallel breakdown could undo suppression by subtraction.
    # Share bands only and omit totals for every metric, even when each cell passes.
    return {
        "schema_version": SCHEMA_VERSION,
        "dataset_kind": dataset_kind,
        "source": SOURCES[dataset_kind],
        "reporting_month": month,
        "metric": metric,
        "cells": [{"category": category, "count_band": published_cells[category]} for category in categories],
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dataset-kind", required=True, choices=SOURCES)
    parser.add_argument("input_file", type=Path)
    args = parser.parse_args(argv)

    try:
        with args.input_file.open("rb") as source:
            raw = source.read(MAX_INPUT_BYTES + 1)
        if len(raw) > MAX_INPUT_BYTES:
            raise InputError("Aggregate input exceeds the 16 KiB size limit.")
        aggregate = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=unique_object)
        report = build_report(aggregate, args.dataset_kind)
    except InputError as error:
        print(error, file=sys.stderr)
        return 2
    except (OSError, ValueError, RecursionError):
        print("Could not read a valid aggregate JSON file.", file=sys.stderr)
        return 2

    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
