#!/usr/bin/env python3
"""Black-box checks against this project's Compose deployment. No third-party Python packages.

--recovery explicitly permits stopping/killing only this Compose project's services.
The suite never removes persistent volumes. Run on a disposable synthetic demo instance.
"""
from __future__ import annotations

import argparse
import base64
import concurrent.futures
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import unittest
import urllib.request
import uuid
import xml.etree.ElementTree as ET

from ehr_client import Client, patient_payload, synthetic_patient

ROOT = Path(__file__).resolve().parents[1]
RECOVERY = False


def compose(*arguments: str, timeout: float = 120) -> subprocess.CompletedProcess:
    return subprocess.run(['docker', 'compose', '--project-directory', str(ROOT), *arguments],
                          cwd=ROOT, text=True, capture_output=True, check=True, timeout=timeout)


def wait_not_running(service: str, timeout: float = 30) -> None:
    # `compose kill` can return while Docker still reports the container running. A `start`
    # issued then is a no-op, and restart: unless-stopped never revives a killed container.
    deadline = time.monotonic() + timeout
    while compose('ps', '-a', '--format', '{{.State}}', service).stdout.strip() == 'running':
        if time.monotonic() > deadline:
            raise TimeoutError(f'{service} still running {timeout}s after kill')
        time.sleep(.2)


def wait_health(client: Client, timeout: float = 150) -> None:
    deadline = time.monotonic() + timeout
    pending = {client.intake_url, client.normalization_url}
    while pending and time.monotonic() < deadline:
        for base in list(pending):
            try:
                if client.request('GET', base + '/actuator/health').status == 200:
                    pending.remove(base)
            except (OSError, TimeoutError):
                pass
        if pending:
            time.sleep(1)
    if pending:
        raise TimeoutError('Services did not become healthy: ' + ', '.join(sorted(pending)))


def normalization_count(table: str, job_id: str) -> int:
    # Both identifiers are generated locally by this suite, never arbitrary SQL input.
    if table not in {'normalization_results', 'normalized_patients', 'request_receipts', 'outbox'}:
        raise ValueError('Unexpected test table')
    canonical_id = str(uuid.UUID(job_id))
    condition = (f"payload::jsonb->>'jobId'='{canonical_id}'" if table == 'outbox'
                 else f"job_id='{canonical_id}'")
    response = compose('exec', '-T', 'normalization-db', 'psql', '-U', 'normalization',
                       '-d', 'normalization', '-At', '-c', f'SELECT count(*) FROM {table} WHERE {condition};')
    return int(response.stdout.strip())


def broker_request(method: str, path: str, body: dict):
    username = os.getenv('RABBITMQ_USER', 'ehr_demo')
    password = os.getenv('RABBITMQ_PASSWORD', 'local-broker-password')
    credentials = base64.b64encode(f'{username}:{password}'.encode()).decode('ascii')
    port = int(os.getenv('RABBITMQ_MANAGEMENT_PORT', '15672'))
    request = urllib.request.Request(f'http://127.0.0.1:{port}/api/{path}',
                                     data=json.dumps(body).encode(), method=method,
                                     headers={'Content-Type': 'application/json', 'Authorization': 'Basic ' + credentials})
    with urllib.request.urlopen(request, timeout=15) as response:
        return json.load(response)


def publish_event(event: dict) -> None:
    response = broker_request('POST', 'exchanges/%2F/ehr.events/publish',
                              {'properties': {'content_type': 'application/json', 'delivery_mode': 2,
                                              'message_id': event['eventId']},
                               'routing_key': 'ingestion.requested.v1', 'payload': json.dumps(event),
                               'payload_encoding': 'string'})
    if not response.get('routed'):
        raise AssertionError('Test request was not routed to the normalization queue')


class PlatformTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.client = Client()
        cls.other = Client(api_key=os.getenv('EHR_OTHER_API_KEY', 'local-other-key'))
        wait_health(cls.client)

    def assert_submitted(self, response):
        self.assertEqual(202, response.status, response.body)
        self.assertTrue(response.body['jobId'])
        return response.body['jobId']

    def assert_success(self, job_id, count=1):
        terminal = self.client.wait_terminal(job_id)
        self.assertEqual('SUCCEEDED', terminal.body['status'], terminal.body)
        self.assertEqual(count, terminal.body['recordCount'])
        result = self.client.result(job_id)
        self.assertEqual(200, result.status, result.body)
        self.assertEqual('SUCCEEDED', result.body['status'])
        self.assertEqual(count, len(result.body['records']))
        return result.body

    def test_fhir_submit_status_result(self):
        job_id = self.assert_submitted(self.client.submit(patient_payload('synthetic-fhir')))
        result = self.assert_success(job_id)
        self.assertEqual('synthetic-fhir', result['records'][0]['sourceId'])
        self.assertEqual('Example', result['records'][0]['familyName'])
        self.assertEqual('1990-04-17', result['records'][0]['birthDate'])

    def test_hl7_submit_status_result(self):
        payload = (ROOT / 'samples' / 'patient.hl7').read_text(encoding='utf-8').replace('\n', '\r')
        job_id = self.assert_submitted(self.client.submit(payload, format='HL7_V2'))
        result = self.assert_success(job_id)
        self.assertEqual('synthetic-patient-002', result['records'][0]['sourceId'])

    def test_concurrent_duplicate_retries_and_conflict(self):
        key, payload = 'concurrent-' + uuid.uuid4().hex, patient_payload()
        with concurrent.futures.ThreadPoolExecutor(max_workers=16) as executor:
            responses = list(executor.map(lambda _: self.client.submit(payload, key), range(32)))
        job_ids = {self.assert_submitted(response) for response in responses}
        self.assertEqual(1, len(job_ids), 'Concurrent retries created multiple jobs')
        job_id = job_ids.pop()
        before = self.assert_success(job_id)
        self.assertEqual(409, self.client.submit(patient_payload('different-patient'), key).status)
        self.assertEqual(job_id, self.assert_submitted(self.client.submit(payload, key)))
        self.assertEqual(before, self.client.result(job_id).body)

    def test_owner_scoping_and_spoofed_identity(self):
        key, payload = 'tenant-' + uuid.uuid4().hex, patient_payload()
        job_id = self.assert_submitted(self.client.submit(payload, key, headers={'X-Client-ID': 'other-client'}))
        self.assert_success(job_id)
        self.assertEqual(404, self.other.status(job_id).status)
        self.assertEqual(404, self.other.result(job_id).status)
        # Idempotency is scoped to the authenticated owner, not globally to a key.
        other_id = self.assert_submitted(self.other.submit(payload, key))
        self.assertNotEqual(job_id, other_id)
        self.assertEqual('SUCCEEDED', self.other.wait_terminal(other_id).body['status'])
        self.assertEqual(404, self.client.status(other_id).status)

    def test_request_validation_and_authentication(self):
        self.assertEqual(401, Client(api_key='definitely-invalid').submit(patient_payload()).status)
        missing_key = self.client.request('POST', self.client.intake_url + '/v1/ingestion-jobs',
                                          {'format': 'FHIR_JSON', 'payload': patient_payload()})
        self.assertEqual(400, missing_key.status)
        self.assertEqual(400, self.client.submit(patient_payload(), key='invalid key').status)
        self.assertEqual(413, self.client.submit('x' * 150000).status)

    def test_partial_bundle_failure_has_no_partial_results(self):
        valid = synthetic_patient('valid-first')
        invalid = synthetic_patient('invalid-second')
        invalid['birthDate'] = '2026-02-30'
        payload = json.dumps({'resourceType': 'Bundle', 'type': 'collection',
                              'entry': [{'resource': valid}, {'resource': invalid}]})
        job_id = self.assert_submitted(self.client.submit(payload))
        status = self.client.wait_terminal(job_id)
        self.assertEqual('FAILED', status.body['status'])
        self.assertEqual(0, status.body['recordCount'])
        result = self.client.result(job_id)
        self.assertEqual(200, result.status)
        self.assertEqual([], result.body['records'])
        self.assertTrue(result.body['errorCode'])

    def test_duplicate_broker_delivery_keeps_one_result_and_completion(self):
        if not RECOVERY:
            self.skipTest('Pass --recovery for Compose/RabbitMQ delivery checks')
        payload = patient_payload()
        submitted = self.client.submit(payload)
        job_id = self.assert_submitted(submitted)
        before = self.assert_success(job_id)
        event_id = str(uuid.uuid4())
        event = {'schemaVersion': 1, 'eventId': event_id, 'jobId': job_id,
                 'clientId': 'demo-client', 'correlationId': submitted.body['correlationId'],
                 'format': 'FHIR_JSON', 'payload': payload, 'submittedAt': submitted.body['submittedAt']}
        publish_event(event)
        deadline = time.monotonic() + 30
        while normalization_count('request_receipts', job_id) != 2:
            if time.monotonic() > deadline:
                self.fail('Replayed request was not consumed and deduplicated')
            time.sleep(.25)
        # A second delivery of the exact same event also leaves the receipt count unchanged.
        publish_event(event)
        time.sleep(1)
        self.assertEqual(2, normalization_count('request_receipts', job_id))
        self.assertEqual(1, normalization_count('normalization_results', job_id))
        self.assertEqual(1, normalization_count('normalized_patients', job_id))
        self.assertEqual(1, normalization_count('outbox', job_id))
        self.assertEqual(before, self.client.result(job_id).body)

    def test_poison_envelope_is_dead_lettered_and_worker_continues(self):
        if not RECOVERY:
            self.skipTest('Pass --recovery for Compose/RabbitMQ delivery checks')
        event_id = str(uuid.uuid4())
        event = {'schemaVersion': 999, 'eventId': event_id, 'jobId': str(uuid.uuid4()),
                 'clientId': 'demo-client', 'correlationId': 'poison-' + uuid.uuid4().hex,
                 'format': 'FHIR_JSON', 'payload': patient_payload(),
                 'submittedAt': datetime.now(timezone.utc).isoformat()}
        publish_event(event)
        deadline = time.monotonic() + 45
        observed = None
        while time.monotonic() < deadline:
            # Management get with requeue is a bounded peek. It never acknowledges or
            # removes another test's message. Keep this synthetic poison as DLQ evidence.
            messages = broker_request('POST', 'queues/%2F/ehr.normalization.v1.dead/get',
                                       {'count': 500, 'ackmode': 'ack_requeue_true',
                                        'encoding': 'auto', 'truncate': 1})
            observed = next((message for message in messages
                             if message.get('properties', {}).get('message_id') == event_id), None)
            if observed is not None:
                break
            time.sleep(.25)
        self.assertIsNotNone(observed, 'Own poison message was not dead-lettered within the bounded retry window')
        deaths = observed['properties'].get('headers', {}).get('x-death', [])
        self.assertTrue(any(death.get('queue') == 'ehr.normalization.v1'
                            and death.get('reason') == 'rejected' for death in deaths))
        self.assertEqual(0, normalization_count('normalization_results', event['jobId']))
        valid_job = self.assert_submitted(self.client.submit(patient_payload()))
        self.assert_success(valid_job)

    def test_worker_and_intake_restart_preserve_queued_job(self):
        if not RECOVERY:
            self.skipTest('Pass --recovery for Compose stop/restart scenarios')
        key, payload = 'restart-' + uuid.uuid4().hex, patient_payload()
        try:
            compose('stop', 'normalization')
            job_id = self.assert_submitted(self.client.submit(payload, key))
            self.assertEqual('QUEUED', self.client.status(job_id).body['status'])
            compose('restart', 'intake')
            # Only intake is expected healthy while the worker remains stopped.
            deadline = time.monotonic() + 90
            while True:
                try:
                    response = self.client.status(job_id)
                    if response.status == 200:
                        break
                except OSError:
                    pass
                if time.monotonic() > deadline:
                    self.fail('Intake did not recover after restart')
                time.sleep(.5)
            self.assertEqual('QUEUED', response.body['status'])
            self.assertEqual(job_id, self.assert_submitted(self.client.submit(payload, key)))
        finally:
            compose('start', 'normalization')
        wait_health(self.client)
        self.assert_success(job_id)

    def test_abrupt_worker_restart_drains_committed_work(self):
        if not RECOVERY:
            self.skipTest('Pass --recovery for Compose stop/restart scenarios')
        jobs = []
        try:
            compose('stop', 'normalization')
            for _ in range(20):
                key, payload = 'kill-' + uuid.uuid4().hex, patient_payload()
                jobs.append((self.assert_submitted(self.client.submit(payload, key)), key, payload))
            compose('start', 'normalization')
            # Deliberately abrupt; exact in-flight point is nondeterministic. Transaction
            # rollback and deduplication are additionally tested with controlled DB ITs.
            time.sleep(2)
            compose('kill', '-s', 'SIGKILL', 'normalization')
            wait_not_running('normalization')
        finally:
            compose('start', 'normalization')
        wait_health(self.client)
        for job_id, key, payload in jobs:
            self.assert_success(job_id)
            self.assertEqual(job_id, self.assert_submitted(self.client.submit(payload, key)))

    def test_broker_outage_commits_then_eventually_delivers(self):
        if not RECOVERY:
            self.skipTest('Pass --recovery for Compose stop/restart scenarios')
        key, payload = 'broker-' + uuid.uuid4().hex, patient_payload()
        try:
            compose('stop', 'rabbitmq')
            job_id = self.assert_submitted(self.client.submit(payload, key))
            self.assertEqual('QUEUED', self.client.status(job_id).body['status'])
            self.assertEqual(job_id, self.assert_submitted(self.client.submit(payload, key)))
            time.sleep(2)
        finally:
            compose('start', 'rabbitmq')
        wait_health(self.client)
        self.assert_success(job_id)


class RecordingResult(unittest.TextTestResult):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.records = []
        self.started = time.monotonic()

    def startTest(self, test):
        self.started = time.monotonic()
        super().startTest(test)

    def _record(self, test, outcome, detail=''):
        self.records.append({'name': test.id(), 'outcome': outcome,
                             'seconds': round(time.monotonic() - self.started, 6), 'detail': detail})

    def addSuccess(self, test):
        self._record(test, 'passed')
        super().addSuccess(test)

    def addFailure(self, test, error):
        self._record(test, 'failed', self._exc_info_to_string(error, test))
        super().addFailure(test, error)

    def addError(self, test, error):
        self._record(test, 'error', self._exc_info_to_string(error, test))
        super().addError(test, error)

    def addSkip(self, test, reason):
        self._record(test, 'skipped', reason)
        super().addSkip(test, reason)


def main():
    global RECOVERY
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--recovery', action='store_true', help='Allow this demo Compose project service stop/kill/restart')
    parser.add_argument('--output', type=Path, default=ROOT / 'system-tests' / 'results' / 'system-tests.json')
    args = parser.parse_args()
    RECOVERY = args.recovery
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(PlatformTests)
    result = unittest.TextTestRunner(verbosity=2, resultclass=RecordingResult).run(suite)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps({'recoveryEnabled': RECOVERY, 'testsRun': result.testsRun,
                                      'successful': result.wasSuccessful(), 'tests': result.records}, indent=2), encoding='utf-8')
    root = ET.Element('testsuite', name='ehr-system-tests', tests=str(result.testsRun),
                      failures=str(len(result.failures)), errors=str(len(result.errors)), skipped=str(len(result.skipped)))
    for record in result.records:
        node = ET.SubElement(root, 'testcase', name=record['name'], time=str(record['seconds']))
        tag = {'failed': 'failure', 'error': 'error', 'skipped': 'skipped'}.get(record['outcome'])
        if tag:
            ET.SubElement(node, tag).text = record['detail']
    ET.ElementTree(root).write(args.output.with_suffix('.xml'), encoding='utf-8', xml_declaration=True)
    return 0 if result.wasSuccessful() else 1


if __name__ == '__main__':
    sys.exit(main())
