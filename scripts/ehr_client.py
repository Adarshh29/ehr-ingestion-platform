"""Small standard-library client; every fixture is synthetic."""
from __future__ import annotations

import json
import os
import time
import urllib.error
import urllib.request
import uuid
from dataclasses import dataclass
from typing import Any


@dataclass
class Response:
    status: int
    body: Any
    headers: dict[str, str]


class Client:
    def __init__(self, intake_url: str | None = None, normalization_url: str | None = None,
                 api_key: str | None = None, timeout: float = 15):
        self.intake_url = (intake_url or os.getenv('EHR_INTAKE_URL', 'http://127.0.0.1:8080')).rstrip('/')
        self.normalization_url = (normalization_url or os.getenv('EHR_NORMALIZATION_URL', 'http://127.0.0.1:8081')).rstrip('/')
        self.api_key = api_key or os.getenv('EHR_API_KEY', 'local-demo-key')
        self.timeout = timeout

    def request(self, method: str, url: str, body: Any = None,
                headers: dict[str, str] | None = None) -> Response:
        request_headers = {'X-API-Key': self.api_key, 'Accept': 'application/json'}
        if headers:
            request_headers.update(headers)
        data = None
        if body is not None:
            data = json.dumps(body, separators=(',', ':')).encode('utf-8')
            request_headers['Content-Type'] = 'application/json'
        request = urllib.request.Request(url, data=data, headers=request_headers, method=method)
        try:
            response = urllib.request.urlopen(request, timeout=self.timeout)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            raw = response.read()
            try:
                value = json.loads(raw) if raw else None
            except (UnicodeDecodeError, json.JSONDecodeError):
                value = {'nonJsonResponse': True}
            return Response(response.status, value, dict(response.headers))

    def submit(self, payload: str, key: str | None = None, format: str = 'FHIR_JSON',
               headers: dict[str, str] | None = None) -> Response:
        combined = {'Idempotency-Key': key or str(uuid.uuid4())}
        combined.update(headers or {})
        return self.request('POST', self.intake_url + '/v1/ingestion-jobs',
                            {'format': format, 'payload': payload}, combined)

    def status(self, job_id: str) -> Response:
        return self.request('GET', self.intake_url + '/v1/ingestion-jobs/' + job_id)

    def result(self, job_id: str) -> Response:
        return self.request('GET', self.normalization_url + '/v1/results/' + job_id)

    def wait_terminal(self, job_id: str, timeout: float = 90, interval: float = .2) -> Response:
        deadline = time.monotonic() + timeout
        while True:
            response = self.status(job_id)
            if response.status != 200:
                raise AssertionError(f'Status endpoint returned HTTP {response.status}')
            if response.body['status'] in ('SUCCEEDED', 'FAILED'):
                return response
            if time.monotonic() >= deadline:
                raise TimeoutError(f'Job {job_id} did not complete within {timeout}s')
            time.sleep(interval)


def synthetic_patient(identifier: str | None = None) -> dict:
    return {'resourceType': 'Patient', 'id': identifier or 'synthetic-' + uuid.uuid4().hex,
            'name': [{'family': 'Example', 'given': ['Alex']}],
            'birthDate': '1990-04-17', 'gender': 'unknown'}


def patient_payload(identifier: str | None = None) -> str:
    return json.dumps(synthetic_patient(identifier), separators=(',', ':'))
