import assert from 'node:assert/strict';
import test from 'node:test';
import { resolveGoogleLoginRedirectUri } from '../src/routes/auth.js';

const callbackPath = '/api/cloud/google-drive/callback';
const frontendOrigin = 'https://cloudora.example';
const apiCallback = 'https://api.cloudora.example/api/cloud/google-drive/callback';
const frontendCallback = `${frontendOrigin}${callbackPath}`;

test('web sign-in uses the API callback instead of a legacy frontend-origin callback', () => {
  assert.equal(
    resolveGoogleLoginRedirectUri({
      platform: 'web',
      origin: frontendOrigin,
      apiCallback,
      savedRedirectUri: frontendCallback,
      configuredRedirectUri: '',
    }),
    apiCallback
  );
});

test('web sign-in honors explicitly configured and custom saved callback URIs', () => {
  assert.equal(
    resolveGoogleLoginRedirectUri({
      platform: 'web',
      origin: frontendOrigin,
      apiCallback,
      savedRedirectUri: 'https://login.cloudora.example/oauth/callback',
      configuredRedirectUri: 'https://configured.cloudora.example/oauth/callback',
    }),
    'https://configured.cloudora.example/oauth/callback'
  );
  assert.equal(
    resolveGoogleLoginRedirectUri({
      platform: 'web',
      origin: frontendOrigin,
      apiCallback,
      savedRedirectUri: 'https://login.cloudora.example/oauth/callback',
      configuredRedirectUri: '',
    }),
    'https://login.cloudora.example/oauth/callback'
  );
});

test('Android sign-in keeps its existing frontend callback selection', () => {
  assert.equal(
    resolveGoogleLoginRedirectUri({
      platform: 'android',
      origin: frontendOrigin,
      apiCallback,
      savedRedirectUri: 'https://login.cloudora.example/oauth/callback',
      configuredRedirectUri: 'https://configured.cloudora.example/oauth/callback',
    }),
    frontendCallback
  );
});
