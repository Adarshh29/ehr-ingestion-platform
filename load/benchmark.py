#!/usr/bin/env python3
"""Reproducible closed-loop synthetic workload. Reports measured values, never estimates.

Each virtual user submits a fresh job, polls until terminal, then submits another.
End-to-end latency includes queueing and polling detection delay (default 100 ms).
HTTP submission latency is reported separately; it does not imply normalization completed.
Submission mode stops at durable HTTP acceptance and never measures worker completion.
"""
from __future__ import annotations

import argparse
import concurrent.futures
from datetime import datetime, timezone
import json
import math
import os
from pathlib import Path
import platform
import statistics
import subprocess
import sys
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
from ehr_client import Client, patient_payload  # noqa: E402


def percentile(values, quantile):
    """Linear interpolation between sorted observations (inclusive endpoints)."""
    if not values:
        return None
    ordered = sorted(values)
    position = (len(ordered) - 1) * quantile
    lower, upper = math.floor(position), math.ceil(position)
    return ordered[lower] + (ordered[upper] - ordered[lower]) * (position - lower)


def distribution(values):
    return {'count': len(values), 'min': min(values) if values else None,
            'mean': statistics.mean(values) if values else None,
            'p50': percentile(values, .50), 'p95': percentile(values, .95),
            'p99': percentile(values, .99), 'max': max(values) if values else None}


def command_metadata(arguments):
    try:
        completed = subprocess.run(arguments, cwd=ROOT, capture_output=True, text=True, timeout=15)
        return completed.stdout.strip() if completed.returncode == 0 else 'unavailable'
    except (OSError, subprocess.TimeoutExpired):
        return 'unavailable'


def run_job(sequence, run_id, args):
    client = Client(timeout=args.request_timeout)
    identifier = f'synthetic-load-{run_id}-{sequence}'
    payload = patient_payload(identifier)
    if args.format == 'HL7_V2':
        payload = (f'MSH|^~\\&|SYNTHETIC|DEMO|EHR|DEMO|20260101120000||ADT^A01|{identifier}|P|2.5\r'
                   f'PID|1||{identifier}^^^DEMO^MR||Example^Alex||19900417|U\r')
    started = time.perf_counter()
    sample = {'sequence': sequence, 'outcome': 'CLIENT_ERROR', 'submissionHttpStatus': None,
              'submissionMs': None, 'completionMs': None}
    try:
        response = client.submit(payload, key=identifier, format=args.format)
        sample['submissionMs'] = (time.perf_counter() - started) * 1000
        sample['submissionHttpStatus'] = response.status
        if response.status != 202:
            sample['outcome'] = 'SUBMISSION_REJECTED'
            return sample
        if args.mode == 'submission':
            sample['outcome'] = 'ACCEPTED'
            return sample
        terminal = client.wait_terminal(response.body['jobId'], timeout=args.completion_timeout,
                                        interval=args.poll_interval)
        sample['completionMs'] = (time.perf_counter() - started) * 1000
        sample['outcome'] = terminal.body['status']
        return sample
    except Exception as error:
        # Record only exception class; never response payloads or API credentials.
        sample['errorType'] = type(error).__name__
        sample['elapsedMs'] = (time.perf_counter() - started) * 1000
        return sample


def summarize(samples, seconds, mode):
    expected_outcome = 'ACCEPTED' if mode == 'submission' else 'SUCCEEDED'
    successful = [sample for sample in samples if sample['outcome'] == expected_outcome]
    accepted = [sample for sample in samples if sample['submissionHttpStatus'] == 202]
    outcomes = {outcome: sum(sample['outcome'] == outcome for sample in samples)
                for outcome in sorted({sample['outcome'] for sample in samples})}
    measured = {'wallSeconds': seconds, 'outcomes': outcomes,
                'completionMeasured': mode == 'end-to-end',
                'acceptedJobs': len(accepted), 'successfulOperations': len(successful),
                'errorRate': (len(samples) - len(successful)) / len(samples) if samples else 0,
                'acceptedJobsPerSecond': len(accepted) / seconds,
                'submissionLatencyMsAcceptedOnly': distribution([sample['submissionMs'] for sample in accepted])}
    if mode == 'end-to-end':
        measured.update({'successfulJobs': len(successful),
                         'completedJobsPerSecond': len(successful) / seconds,
                         'observedCompletionLatencyMsSuccessfulOnly': distribution([sample['completionMs'] for sample in successful])})
    return measured


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jobs', type=int, default=200)
    parser.add_argument('--concurrency', type=int, default=8)
    parser.add_argument('--warmup', type=int, default=10)
    parser.add_argument('--mode', choices=['submission', 'end-to-end'], default='end-to-end')
    parser.add_argument('--format', choices=['FHIR_JSON', 'HL7_V2'], default='FHIR_JSON')
    parser.add_argument('--request-timeout', type=float, default=15)
    parser.add_argument('--completion-timeout', type=float, default=120)
    parser.add_argument('--poll-interval', type=float, default=.1)
    parser.add_argument('--output', type=Path, default=None)
    args = parser.parse_args()
    if not (1 <= args.jobs <= 100000 and 1 <= args.concurrency <= 256 and 0 <= args.warmup <= 1000):
        parser.error('jobs must be 1..100000, concurrency 1..256, warmup 0..1000')
    if min(args.request_timeout, args.completion_timeout, args.poll_interval) <= 0:
        parser.error('Timeouts and polling interval must be positive')
    run_id = uuid.uuid4().hex[:12]
    client = Client(timeout=args.request_timeout)
    bases = (client.intake_url,) if args.mode == 'submission' else (client.intake_url, client.normalization_url)
    for base in bases:
        try:
            healthy = client.request('GET', base + '/actuator/health').status == 200
        except OSError:
            healthy = False
        if not healthy:
            parser.error('Services used by the selected mode must be healthy before collecting measurements')
    for index in range(args.warmup):
        result = run_job(index, 'warmup-' + run_id, args)
        if result['outcome'] != ('ACCEPTED' if args.mode == 'submission' else 'SUCCEEDED'):
            parser.error('Warmup failed; fix the deployment before benchmarking: ' + result['outcome'])
    # Metadata is collected before timing; it cannot inflate measured throughput/latency.
    environment = {'platform': platform.platform(), 'python': platform.python_version(),
                   'logicalCpus': os.cpu_count(),
                   'gitRevision': command_metadata(['git', 'rev-parse', 'HEAD']),
                   'composeImages': command_metadata(['docker', 'compose', 'images', '--format', 'json']),
                   'dockerVersion': command_metadata(['docker', 'version', '--format', '{{.Server.Version}}'])}
    started_at = datetime.now(timezone.utc).isoformat()
    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        samples = list(pool.map(lambda index: run_job(index, run_id, args), range(args.jobs)))
    seconds = time.perf_counter() - started
    measured = summarize(samples, seconds, args.mode)
    report = {'schemaVersion': 1, 'runId': run_id, 'startedAtUtc': started_at,
              'workload': {'mode': args.mode,
                           'model': 'closed-loop-submit' if args.mode == 'submission' else 'closed-loop-submit-and-poll',
                           'jobs': args.jobs,
                           'concurrency': args.concurrency, 'warmupJobsExcluded': args.warmup,
                           'format': args.format, 'syntheticPatientsPerJob': 1,
                           'pollIntervalSeconds': args.poll_interval,
                           'requestTimeoutSeconds': args.request_timeout,
                           'completionTimeoutSeconds': args.completion_timeout},
              'environment': environment,
              'measurements': measured,
              'limitations': ['Submission mode measures HTTP acceptance only, not normalization or completed-job throughput.',
                              'Closed-loop end-to-end throughput includes polling and is not maximum arrival-rate capacity.',
                              'Completion timing includes polling detection delay and client scheduling.',
                              'Client and services may compete for host resources; environment metadata must accompany comparisons.',
                              'Failed and timed-out jobs are excluded from successful-latency percentiles and counted in errorRate.',
                              'This harness does not measure database saturation; capture the separate diagnostics during the run.'],
              'samples': samples}
    output = args.output or ROOT / 'load' / 'results' / f'{run_id}.json'
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, indent=2), encoding='utf-8')
    print(json.dumps({'report': str(output.resolve()), 'measurements': report['measurements']}, indent=2))
    return 0 if measured['successfulOperations'] == args.jobs else 1


if __name__ == '__main__':
    sys.exit(main())
