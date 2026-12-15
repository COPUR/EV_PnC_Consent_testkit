import http from 'k6/http';
import { check } from 'k6';

function stripTrailingSlash(url) {
  return url ? url.replace(/\/+$/, '') : '';
}

function normalizePath(path) {
  if (!path) {
    return '/v1/decisions/evaluate';
  }
  return path.startsWith('/') ? path : `/${path}`;
}

function parsePositiveInt(raw, fallback) {
  const parsed = Number.parseInt(raw, 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

const BASE_URL = stripTrailingSlash(__ENV.PDP_BASE_URL || 'http://localhost:8080');
const EVALUATE_PATH = normalizePath(__ENV.PDP_EVALUATE_PATH || '/v1/decisions/evaluate');
const TENANT_ID = __ENV.TENANT_ID || 'tr-evpnc-emsp-01';
const DRIVER_REF = __ENV.DRIVER_REF || 'drv_load_test_001';
const HUB_ID = __ENV.HUB_ID || 'hubject';
const PURPOSE_CODE = __ENV.PURPOSE_CODE || 'ROAMING_TOKEN_SYNC';
const PARSED_CATEGORIES = (__ENV.DATA_CATEGORIES || 'TOKEN_UID')
  .split(',')
  .map((item) => item.trim())
  .filter((item) => item.length > 0);
const DATA_CATEGORIES = PARSED_CATEGORIES.length > 0 ? PARSED_CATEGORIES : ['TOKEN_UID'];

const START_RPS = parsePositiveInt(__ENV.PDP_START_RPS, 1000);
const PEAK_RPS = Math.max(START_RPS, parsePositiveInt(__ENV.PDP_PEAK_RPS, 2000));
const MIN_THROUGHPUT_RPS = parsePositiveInt(__ENV.PDP_MIN_RPS, START_RPS);
const PRE_ALLOCATED_VUS = parsePositiveInt(__ENV.PDP_PRE_ALLOCATED_VUS, 200);
const MAX_VUS = Math.max(PRE_ALLOCATED_VUS, parsePositiveInt(__ENV.PDP_MAX_VUS, 1000));
const WARMUP_DURATION = __ENV.PDP_WARMUP_DURATION || '30s';
const RAMP_DURATION = __ENV.PDP_RAMP_DURATION || '60s';
const SUSTAIN_DURATION = __ENV.PDP_SUSTAIN_DURATION || '60s';

export const options = {
  scenarios: {
    pdp_ramp_1k_to_2k_rps: {
      executor: 'ramping-arrival-rate',
      startRate: START_RPS,
      timeUnit: '1s',
      preAllocatedVUs: PRE_ALLOCATED_VUS,
      maxVUs: MAX_VUS,
      stages: [
        { target: START_RPS, duration: WARMUP_DURATION },
        { target: PEAK_RPS, duration: RAMP_DURATION },
        { target: PEAK_RPS, duration: SUSTAIN_DURATION },
      ],
    },
  },
  thresholds: {
    http_req_duration: ['p(95)<50'],
    'http_req_duration{endpoint:pdp_evaluate}': ['p(95)<=50'],
    'http_reqs{endpoint:pdp_evaluate}': [`rate>=${MIN_THROUGHPUT_RPS}`],
    http_req_failed: ['rate<0.01'],
    checks: ['rate>0.99'],
  },
};

function normalizeBearerToken(raw) {
  const trimmed = (raw || '').trim().replace(/^Bearer\s+/i, '').trim();
  const segments = trimmed.split('.');
  if (!trimmed || segments.length !== 3 || segments.some((segment) => segment.length === 0)) {
    throw new Error(
      'Valid 3-segment Bearer JWT is required. Set PDP_BEARER_TOKEN (or BEARER_TOKEN), ' +
        'or configure OIDC_TOKEN_URL / OIDC_ISSUER_URL with OIDC credentials.'
    );
  }
  return trimmed;
}

function resolveOidcTokenEndpoint() {
  const directUrl = (__ENV.OIDC_TOKEN_URL || '').trim();
  if (directUrl) {
    return directUrl;
  }

  const issuerUrl = stripTrailingSlash((__ENV.OIDC_ISSUER_URL || '').trim());
  if (!issuerUrl) {
    return '';
  }

  const discoveryRes = http.get(`${issuerUrl}/.well-known/openid-configuration`, {
    tags: { endpoint: 'oidc_discovery' },
  });
  if (discoveryRes.status !== 200) {
    throw new Error(
      `OIDC discovery failed (${discoveryRes.status}) at ${issuerUrl}/.well-known/openid-configuration`
    );
  }

  let tokenEndpoint = '';
  try {
    const body = discoveryRes.json();
    tokenEndpoint = (body && body.token_endpoint) || '';
  } catch (_) {
    tokenEndpoint = '';
  }

  if (!tokenEndpoint) {
    return `${issuerUrl}/oauth/token`;
  }
  return tokenEndpoint.startsWith('/') ? `${issuerUrl}${tokenEndpoint}` : tokenEndpoint;
}

function fetchOidcBearerToken() {
  const tokenEndpoint = resolveOidcTokenEndpoint();
  if (!tokenEndpoint) {
    return '';
  }

  const clientId = (__ENV.OIDC_CLIENT_ID || '').trim();
  const clientSecret = (__ENV.OIDC_CLIENT_SECRET || '').trim();
  const username = (__ENV.OIDC_USERNAME || '').trim();
  const password = (__ENV.OIDC_PASSWORD || '').trim();

  let tokenRes;
  if (clientId && clientSecret) {
    const formBody = {
      grant_type: 'client_credentials',
      client_id: clientId,
      client_secret: clientSecret,
    };
    if ((__ENV.OIDC_SCOPE || '').trim()) {
      formBody.scope = __ENV.OIDC_SCOPE.trim();
    }
    if ((__ENV.OIDC_AUDIENCE || '').trim()) {
      formBody.audience = __ENV.OIDC_AUDIENCE.trim();
    }
    tokenRes = http.post(tokenEndpoint, formBody, {
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      tags: { endpoint: 'oidc_token' },
    });
  } else if (username && password) {
    tokenRes = http.post(
      tokenEndpoint,
      JSON.stringify({
        username,
        password,
        tenant_id: TENANT_ID,
      }),
      {
        headers: { 'Content-Type': 'application/json' },
        tags: { endpoint: 'oidc_token' },
      }
    );
  } else {
    throw new Error(
      'OIDC token endpoint configured without credentials. ' +
        'Set OIDC_CLIENT_ID/OIDC_CLIENT_SECRET or OIDC_USERNAME/OIDC_PASSWORD.'
    );
  }

  if (tokenRes.status !== 200) {
    throw new Error(`OIDC token request failed (${tokenRes.status}) at ${tokenEndpoint}`);
  }

  let accessToken = '';
  try {
    const body = tokenRes.json();
    accessToken = (body && (body.access_token || body.id_token)) || '';
  } catch (_) {
    accessToken = '';
  }
  return accessToken;
}

export function setup() {
  const directToken = __ENV.PDP_BEARER_TOKEN || __ENV.BEARER_TOKEN || '';
  const rawToken = directToken.trim() ? directToken : fetchOidcBearerToken();
  return {
    bearerToken: normalizeBearerToken(rawToken),
  };
}

export default function (data) {
  const bearerToken = data && data.bearerToken ? data.bearerToken : '';
  const payload = JSON.stringify({
    driverRef: DRIVER_REF,
    hubId: HUB_ID,
    purposeCode: PURPOSE_CODE,
    requestedDataCategories: DATA_CATEGORIES,
    correlationId: `corr-k6-${__VU}-${__ITER}`,
  });

  const params = {
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${bearerToken}`,
      'X-Tenant-Id': TENANT_ID,
    },
    tags: {
      endpoint: 'pdp_evaluate',
    },
  };

  const res = http.post(`${BASE_URL}${EVALUATE_PATH}`, payload, params);
  check(res, {
    'status is 200': (r) => r.status === 200,
    'has outcome': (r) => {
      try {
        const body = r.json();
        return Boolean(
          body && (body.outcome === 'ALLOW' || body.outcome === 'PERMIT' || body.outcome === 'DENY')
        );
      } catch (_) {
        return false;
      }
    },
  });
}
