'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');

const gate = require(path.join(
  __dirname,
  '..',
  '.github',
  'scripts',
  'auto-merge-gate.cjs'
));

test('guards all original build/infra paths and new catalog/launcher IA paths', () => {
  const guardedPaths = [
    '.github/workflows/auto-merge.yml',
    'AGENTS.md',
    'POCKETKIT_UPDATE_ARCHIVE.md',
    'app/build.gradle',
    'app/lint-baseline.xml',
    'build.gradle',
    'settings.gradle',
    'gradle.properties',
    'gradle/wrapper/gradle-wrapper.properties',
    'gradlew',
    'gradlew.bat',
    'app/src/main/AndroidManifest.xml',
    'app/libs/snakeyaml-2.0.jar',
    'tools/fetch-libbox.py',
    'app/src/main/java/cn/xianhua/pocketkit/ToolCatalog.java',
    'app/src/main/assets/selected-tools.json',
    'app/src/main/java/cn/xianhua/pocketkit/MainActivity.java',
    'app/src/main/java/cn/xianhua/pocketkit/LauncherRouting.java',
    'app/src/main/java/cn/xianhua/pocketkit/LabsSheet.java',
    'app/src/main/java/cn/xianhua/pocketkit/ToolRegistry.java',
    'app/src/main/java/cn/xianhua/pocketkit/WorkbenchTabBar.java',
  ];

  for (const filename of guardedPaths) {
    const res = gate.evaluatePullRequestRisk({
      title: 'fix: routine update',
      body: 'Small change',
      files: [{ filename, status: 'modified' }],
    });
    assert.equal(res.isHighRisk, true, `Expected ${filename} to be high-risk`);
    assert.deepEqual(res.riskyPaths, [filename]);
  }
});

test('allows low-risk bug fixes with no guarded paths, deletions, or warnings', () => {
  const res = gate.evaluatePullRequestRisk({
    title: 'fix(calculator): handle division by zero',
    body: 'Fixes a crash when dividing by zero. Passes CI and lint.',
    files: [
      {
        filename: 'app/src/main/java/cn/xianhua/pocketkit/core/CalcTool.java',
        status: 'modified',
      },
      {
        filename: 'app/src/test/java/cn/xianhua/pocketkit/core/CalcToolTest.java',
        status: 'added',
      },
    ],
  });

  assert.equal(res.isHighRisk, false);
  assert.deepEqual(res.riskyPaths, []);
  assert.deepEqual(res.deletedFiles, []);
  assert.deepEqual(res.bodyWarnings, []);
});

test('flags deleted source and resource files', () => {
  const res = gate.evaluatePullRequestRisk({
    title: 'refactor: clean up old tools',
    body: 'Removes unused classes.',
    files: [
      {
        filename: 'app/src/main/java/cn/xianhua/pocketkit/DailyNews.java',
        status: 'removed',
      },
      {
        filename: 'app/src/main/res/drawable/ic_legacy.xml',
        status: 'removed',
      },
      {
        filename: 'app/src/main/java/cn/xianhua/pocketkit/SomeHelper.java',
        status: 'modified',
      },
    ],
  });

  assert.equal(res.isHighRisk, true);
  assert.deepEqual(res.deletedFiles, [
    'app/src/main/java/cn/xianhua/pocketkit/DailyNews.java',
    'app/src/main/res/drawable/ic_legacy.xml',
  ]);
  assert.deepEqual(res.riskyPaths, []);
});

test('flags renamed files whose previous_filename matches highRiskPatterns', () => {
  const res = gate.evaluatePullRequestRisk({
    title: 'refactor: move catalog file',
    body: 'Renames ToolCatalog.',
    files: [
      {
        filename: 'app/src/main/java/cn/xianhua/pocketkit/ToolCatalogV2.java',
        previous_filename:
          'app/src/main/java/cn/xianhua/pocketkit/ToolCatalog.java',
        status: 'renamed',
      },
    ],
  });

  assert.equal(res.isHighRisk, true);
  assert.deepEqual(res.riskyPaths, [
    'app/src/main/java/cn/xianhua/pocketkit/ToolCatalog.java -> app/src/main/java/cn/xianhua/pocketkit/ToolCatalogV2.java',
  ]);
});

test('detects owner-review warning phrases in PR title and body (case-insensitive)', () => {
  const warningCases = [
    {
      title: 'chore: update catalog',
      body: 'Owner Review Required: this PR must not bypass owner approval via auto-merge.',
      expected: ['Owner Review Required', 'must not bypass owner approval'],
    },
    {
      title: 'DO NOT AUTO-MERGE: experimental UI',
      body: '',
      expected: ['do not auto-merge'],
    },
    {
      title: 'feat: risky change',
      body: 'This change requires owner review before landing.',
      expected: ['requires owner review'],
    },
    {
      title: 'chore: manual merge only',
      body: 'Please wait for owner.',
      expected: ['manual merge only'],
    },
    {
      title: 'chore: 需主人审核',
      body: '禁止自动合并',
      expected: ['禁止自动合并', '需主人审核'],
    },
  ];

  for (const tc of warningCases) {
    const res = gate.evaluatePullRequestRisk({
      title: tc.title,
      body: tc.body,
      files: [
        {
          filename: 'app/src/main/java/cn/xianhua/pocketkit/core/SafeFile.java',
          status: 'modified',
        },
      ],
    });
    assert.equal(res.isHighRisk, true, `Expected warning match for: ${tc.title}`);
    for (const label of tc.expected) {
      assert.ok(
        res.bodyWarnings.includes(label),
        `Expected bodyWarnings to include "${label}", got ${JSON.stringify(res.bodyWarnings)}`
      );
    }
  }
});

test('does not false-positive on benign mentions of auto-merge in PR body', () => {
  const res = gate.evaluatePullRequestRisk({
    title: 'fix: minor typo in string',
    body: 'Low-risk fix ready for auto-merge once CI is green.',
    files: [
      {
        filename: 'app/src/main/java/cn/xianhua/pocketkit/core/SafeFile.java',
        status: 'modified',
      },
    ],
  });
  assert.equal(res.isHighRisk, false);
  assert.deepEqual(res.bodyWarnings, []);
});

test('verifies owner approval strictly matches owner 571242, headSha, and latest decisive review', () => {
  const sha1 = '1111111111111111111111111111111111111111';
  const sha2 = '2222222222222222222222222222222222222222';

  // Empty reviews -> false
  assert.equal(gate.hasValidOwnerApproval([], sha1), false);

  // Approval from non-owner -> false
  assert.equal(
    gate.hasValidOwnerApproval(
      [
        {
          id: 1,
          user: { login: 'some-bot' },
          state: 'APPROVED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:00:00Z',
        },
      ],
      sha1
    ),
    false
  );

  // Owner approval on exact headSha -> true
  assert.equal(
    gate.hasValidOwnerApproval(
      [
        {
          id: 2,
          user: { login: '571242' },
          state: 'APPROVED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:00:00Z',
        },
      ],
      sha1
    ),
    true
  );

  // Owner approval on stale commit -> false
  assert.equal(
    gate.hasValidOwnerApproval(
      [
        {
          id: 3,
          user: { login: '571242' },
          state: 'APPROVED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:00:00Z',
        },
      ],
      sha2
    ),
    false
  );

  // Owner approval followed by COMMENTED -> still true
  assert.equal(
    gate.hasValidOwnerApproval(
      [
        {
          id: 4,
          user: { login: '571242' },
          state: 'APPROVED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:00:00Z',
        },
        {
          id: 5,
          user: { login: '571242' },
          state: 'COMMENTED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:05:00Z',
        },
      ],
      sha1
    ),
    true
  );

  // Owner approval followed by CHANGES_REQUESTED -> false
  assert.equal(
    gate.hasValidOwnerApproval(
      [
        {
          id: 6,
          user: { login: '571242' },
          state: 'APPROVED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:00:00Z',
        },
        {
          id: 7,
          user: { login: '571242' },
          state: 'CHANGES_REQUESTED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:10:00Z',
        },
      ],
      sha1
    ),
    false
  );

  // Owner CHANGES_REQUESTED on old commit, then APPROVED on new headSha -> true
  assert.equal(
    gate.hasValidOwnerApproval(
      [
        {
          id: 8,
          user: { login: '571242' },
          state: 'CHANGES_REQUESTED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:00:00Z',
        },
        {
          id: 9,
          user: { login: '571242' },
          state: 'APPROVED',
          commit_id: sha2,
          submitted_at: '2027-01-01T10:20:00Z',
        },
      ],
      sha2
    ),
    true
  );

  // Dismissed review -> false
  assert.equal(
    gate.hasValidOwnerApproval(
      [
        {
          id: 10,
          user: { login: '571242' },
          state: 'DISMISSED',
          commit_id: sha1,
          submitted_at: '2027-01-01T10:00:00Z',
        },
      ],
      sha1
    ),
    false
  );
});

test('formats needs-human comment with all triggered reasons and detects duplicate SHA comments', () => {
  const sha1 = 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa';
  const sha2 = 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb';
  const evaluation = gate.evaluatePullRequestRisk({
    title: 'chore: curate catalog',
    body: 'Owner Review Required before merge.',
    files: [
      {
        filename: 'app/src/main/java/cn/xianhua/pocketkit/ToolCatalog.java',
        status: 'modified',
      },
      {
        filename: 'app/src/main/java/cn/xianhua/pocketkit/DailyNews.java',
        status: 'removed',
      },
    ],
  });

  const commentBody = gate.formatNeedsHumanComment({
    headSha: sha1,
    evaluation,
  });

  assert.ok(commentBody.includes(gate.buildCommentMarker(sha1)));
  assert.ok(commentBody.includes('ToolCatalog.java'));
  assert.ok(commentBody.includes('DailyNews.java'));
  assert.ok(commentBody.includes('Owner Review Required'));
  assert.ok(commentBody.includes('@571242'));

  assert.equal(
    gate.hasNeedsHumanCommentForSha([{ body: commentBody }], sha1),
    true
  );
  assert.equal(
    gate.hasNeedsHumanCommentForSha([{ body: commentBody }], sha2),
    false
  );
});
