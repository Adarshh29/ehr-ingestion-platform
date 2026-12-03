import unittest
from types import SimpleNamespace
from unittest.mock import patch

from benchmark import distribution, percentile, run_job, summarize


class MeasurementTests(unittest.TestCase):
    def test_percentile_interpolates_and_does_not_mutate_samples(self):
        values = [100, 0, 20, 10]
        self.assertEqual(15, percentile(values, .5))
        self.assertAlmostEqual(88, percentile(values, .95))
        self.assertEqual([100, 0, 20, 10], values)

    def test_empty_sample_has_no_invented_latency(self):
        result = distribution([])
        self.assertEqual(0, result['count'])
        self.assertIsNone(result['p99'])
        self.assertIsNone(result['mean'])

    def test_single_sample(self):
        self.assertEqual(42, percentile([42], .99))

    def test_submission_mode_does_not_poll_worker(self):
        with patch('benchmark.Client') as client:
            client.return_value.submit.return_value = SimpleNamespace(status=202, body={'jobId': 'demo'})
            sample = run_job(1, 'test', SimpleNamespace(request_timeout=5, format='FHIR_JSON', mode='submission'))
            self.assertEqual('ACCEPTED', sample['outcome'])
            self.assertIsNone(sample['completionMs'])
            client.return_value.wait_terminal.assert_not_called()

    def test_submission_summary_does_not_claim_completion(self):
        samples = [{'outcome': 'ACCEPTED', 'submissionHttpStatus': 202, 'submissionMs': 10, 'completionMs': None},
                   {'outcome': 'SUBMISSION_REJECTED', 'submissionHttpStatus': 503, 'submissionMs': 20, 'completionMs': None}]
        measured = summarize(samples, 2, 'submission')
        self.assertFalse(measured['completionMeasured'])
        self.assertEqual(.5, measured['errorRate'])
        self.assertEqual(.5, measured['acceptedJobsPerSecond'])
        self.assertNotIn('completedJobsPerSecond', measured)
        self.assertNotIn('observedCompletionLatencyMsSuccessfulOnly', measured)


if __name__ == '__main__':
    unittest.main()
