import assert from 'node:assert/strict';
import test from 'node:test';
import {
  resolveGoogleDriveRedirectUri,
  resolveGoogleLoginRedirectUri,
} from '../src/routes/auth.js';
import { buildGoogleAuthUrl } from '../src/services/storage/GoogleDrivePoolProvider.js';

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

test('Drive account linking replaces a saved frontend callback with the API callback', () => {
  assert.equal(
    resolveGoogleDriveRedirectUri({
      origin: frontendOrigin,
      apiCallback,
      savedRedirectUri: frontendCallback,
      configuredRedirectUri: '',
    }),
    apiCallback
  );
});

test('Drive account linking preserves a custom saved OAuth callback', () => {
  assert.equal(
    resolveGoogleDriveRedirectUri({
      origin: frontendOrigin,
      apiCallback,
      savedRedirectUri: 'https://login.cloudora.example/oauth/callback',
      configuredRedirectUri: 'https://configured.cloudora.example/oauth/callback',
    }),
    'https://login.cloudora.example/oauth/callback'
  );
});

test('Drive account linking asks Google to show the account picker', () => {
  const authUrl = new URL(
    buildGoogleAuthUrl({
      state: 'test-state',
      redirectUri: apiCallback,
      clientId: 'test-client-id',
    })
  );
  assert.equal(authUrl.searchParams.get('prompt'), 'select_account consent');
});
