import test from 'node:test';
import assert from 'node:assert/strict';

test('required check blocks a failing web test', () => assert.equal(1, 2));
