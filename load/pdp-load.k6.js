import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.PDP_BASE_URL || 'http://localhost:8080';
const TENANT_ID = __ENV.TENANT_ID || 'tr-evpnc-emsp-01';

export const options = {
  scenarios: {
    pdp_ramp_1k_to_2k_rps: {
      executor: 'ramping-arrival-rate',
      startRate: 1000,
      timeUnit: '1s',
      preAllocatedVUs: 200,
      maxVUs: 1000,
      stages: [
        { target: 1000, duration: '30s' },
        { target: 2000, duration: '60s' },
        { target: 2000, duration: '60s' },
      ],
    },
  },
  thresholds: {
    http_req_duration: ['p(95)<50'],
    http_req_failed: ['rate<0.01'],
  },
};

export default function () {
  const payload = JSON.stringify({
    driverRef: 'drv_load_test_001',
    hubId: 'hubject',
    purposeCode: 'ROAMING_TOKEN_SYNC',
    requestedDataCategories: ['TOKEN_UID'],
    correlationId: `corr-k6-${__VU}-${__ITER}`,
  });

  const params = {
    headers: {
      'Content-Type': 'application/json',
      'X-Tenant-Id': TENANT_ID,
    },
  };

  const res = http.post(`${BASE_URL}/v1/decisions:evaluate`, payload, params);
  check(res, {
    'status is 200': (r) => r.status === 200,
    'has outcome': (r) => {
      const body = r.json();
      return body && (body.outcome === 'ALLOW' || body.outcome === 'DENY');
    },
  });
}
