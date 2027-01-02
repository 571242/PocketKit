'use strict';

const OWNER_LOGIN = '571242';

const HIGH_RISK_PATTERNS = [
  /^\.github\//,
  /^AGENTS\.md$/,
  /^POCKETKIT_UPDATE_ARCHIVE\.md$/,
  /^app\/build\.gradle$/,
  /^app\/lint-baseline\.xml$/,
  /^build\.gradle$/,
  /^settings\.gradle$/,
  /^gradle\.properties$/,
  /^gradle\//,
  /^gradlew(\.bat)?$/,
  /^app\/src\/main\/AndroidManifest\.xml$/,
  /^app\/libs\//,
  /^tools\/fetch-libbox\.py$/,
  // Catalog and launcher IA files
  /^app\/src\/main\/java\/cn\/xianhua\/pocketkit\/ToolCatalog\.java$/,
  /^app\/src\/main\/assets\/selected-tools\.json$/,
  /^app\/src\/main\/java\/cn\/xianhua\/pocketkit\/MainActivity\.java$/,
  /^app\/src\/main\/java\/cn\/xianhua\/pocketkit\/LauncherRouting\.java$/,
  /^app\/src\/main\/java\/cn\/xianhua\/pocketkit\/LabsSheet\.java$/,
  /^app\/src\/main\/java\/cn\/xianhua\/pocketkit\/ToolRegistry\.java$/,
  /^app\/src\/main\/java\/cn\/xianhua\/pocketkit\/WorkbenchTabBar\.java$/,
];

const SOURCE_OR_RESOURCE_PREFIXES = ['app/src/', 'tools/'];

const SOURCE_OR_RESOURCE_EXTENSIONS =
  /\.(java|kt|kts|xml|json|js|cjs|mjs|ts|py|sh|ps1|gradle|properties|html|css|svg|png|webp|jpg|jpeg|gif|ico|ttf|otf|woff2?|srs|yml|yaml)$/i;

const PR_WARNING_PATTERNS = [
  { label: 'Owner Review Required', regex: /\bowner\s+review\s+required\b/i },
  { label: 'do not auto-merge', regex: /\bdo\s+not\s+auto[-\s]?merge\b/i },
  { label: "don't auto-merge", regex: /\bdon['’]?t\s+auto[-\s]?merge\b/i },
  {
    label: 'must not bypass owner approval',
    regex: /\bmust\s+not\s+bypass\s+owner\s+(?:approval|review)\b/i,
  },
  {
    label: 'requires owner review',
    regex: /\brequires?\s+owner\s+(?:review|approval)\b/i,
  },
  {
    label: 'needs owner review',
    regex: /\bneeds?\s+owner\s+(?:review|approval)\b/i,
  },
  { label: 'no auto-merge', regex: /\bno\s+auto[-\s]?merge\b/i },
  { label: 'manual merge only', regex: /\bmanual\s+merge\s+only\b/i },
  { label: '禁止自动合并', regex: /禁止自动合并/ },
  { label: '不得绕过审核', regex: /不得绕过.*(?:审核|批准)/ },
  { label: '需主人审核', regex: /需(?:要)?主人(?:审核|批准)/ },
];

function isHighRiskPath(filename) {
  if (typeof filename !== 'string' || !filename) {
    return false;
  }
  return HIGH_RISK_PATTERNS.some((re) => re.test(filename));
}

function isSourceOrResourceFile(filename) {
  if (typeof filename !== 'string' || !filename) {
    return false;
  }
  if (SOURCE_OR_RESOURCE_PREFIXES.some((prefix) => filename.startsWith(prefix))) {
    return true;
  }
  return SOURCE_OR_RESOURCE_EXTENSIONS.test(filename);
}

function evaluatePullRequestRisk({ title = '', body = '', files = [] } = {}) {
  const riskyPaths = [];
  const riskyPathSet = new Set();
  const deletedFiles = [];
  const deletedFileSet = new Set();
  const bodyWarnings = [];
  const bodyWarningSet = new Set();

  const addRiskyPath = (entry) => {
    if (!riskyPathSet.has(entry)) {
      riskyPathSet.add(entry);
      riskyPaths.push(entry);
    }
  };

  for (const file of files || []) {
    if (!file || typeof file !== 'object') {
      continue;
    }
    const filename = typeof file.filename === 'string' ? file.filename : '';
    const previousFilename =
      typeof file.previous_filename === 'string' ? file.previous_filename : '';

    if (isHighRiskPath(filename)) {
      addRiskyPath(filename);
    }
    if (previousFilename && isHighRiskPath(previousFilename)) {
      addRiskyPath(`${previousFilename} -> ${filename}`);
    }
    if (file.status === 'removed' && isSourceOrResourceFile(filename)) {
      if (!deletedFileSet.has(filename)) {
        deletedFileSet.add(filename);
        deletedFiles.push(filename);
      }
    }
  }

  const combinedText = `${title || ''}\n${body || ''}`;
  for (const { label, regex } of PR_WARNING_PATTERNS) {
    if (regex.test(combinedText) && !bodyWarningSet.has(label)) {
      bodyWarningSet.add(label);
      bodyWarnings.push(label);
    }
  }

  return {
    isHighRisk:
      riskyPaths.length > 0 ||
      deletedFiles.length > 0 ||
      bodyWarnings.length > 0,
    riskyPaths,
    deletedFiles,
    bodyWarnings,
  };
}

function parseTimestamp(value) {
  if (!value) {
    return 0;
  }
  const parsed = Date.parse(value);
  return Number.isNaN(parsed) ? 0 : parsed;
}

function hasValidOwnerApproval(reviews, headSha, ownerLogin = OWNER_LOGIN) {
  if (!headSha || !ownerLogin || !Array.isArray(reviews)) {
    return false;
  }
  const targetOwner = ownerLogin.toLowerCase();
  const decisiveOwnerReviews = reviews
    .filter((review) => {
      if (!review || !review.user || typeof review.user.login !== 'string') {
        return false;
      }
      if (review.user.login.toLowerCase() !== targetOwner) {
        return false;
      }
      return (
        review.state === 'APPROVED' || review.state === 'CHANGES_REQUESTED'
      );
    })
    .sort((a, b) => {
      const timeDiff =
        parseTimestamp(a.submitted_at) - parseTimestamp(b.submitted_at);
      if (timeDiff !== 0) {
        return timeDiff;
      }
      return (Number(a.id) || 0) - (Number(b.id) || 0);
    });

  if (decisiveOwnerReviews.length === 0) {
    return false;
  }
  const latest = decisiveOwnerReviews[decisiveOwnerReviews.length - 1];
  return latest.state === 'APPROVED' && latest.commit_id === headSha;
}

function buildCommentMarker(headSha) {
  return `<!-- auto-merge-gate:needs-human sha:${headSha} -->`;
}

function hasNeedsHumanCommentForSha(comments, headSha) {
  if (!headSha || !Array.isArray(comments)) {
    return false;
  }
  const marker = buildCommentMarker(headSha);
  return comments.some(
    (comment) =>
      comment && typeof comment.body === 'string' && comment.body.includes(marker)
  );
}

function formatNeedsHumanComment({
  headSha,
  ownerLogin = OWNER_LOGIN,
  evaluation,
}) {
  const lines = [
    buildCommentMarker(headSha),
    '此 PR 触发了以下自动合并保护门禁，已自动拦截并打上 `needs-human` 标签，不会自动合并：',
    '',
  ];

  if (evaluation.riskyPaths.length > 0) {
    lines.push('### 受保护高危/目录/启动器路径');
    for (const p of evaluation.riskyPaths) {
      lines.push(`- \`${p}\``);
    }
    lines.push('');
  }

  if (evaluation.deletedFiles.length > 0) {
    lines.push('### 删除源码/资源文件');
    for (const f of evaluation.deletedFiles) {
      lines.push(`- \`${f}\``);
    }
    lines.push('');
  }

  if (evaluation.bodyWarnings.length > 0) {
    lines.push('### PR 标题/正文包含人工审核警告');
    for (const w of evaluation.bodyWarnings) {
      lines.push(`- 命中规则：\`${w}\``);
    }
    lines.push('');
  }

  lines.push(
    `需要仓库所有者 @${ownerLogin} 对当前提交 \`${headSha}\` 提交 \`APPROVED\` 审查（且无后续 \`CHANGES_REQUESTED\`）后才允许自动合并，或由所有者手动合并。`
  );

  return lines.join('\n');
}

module.exports = {
  OWNER_LOGIN,
  HIGH_RISK_PATTERNS,
  PR_WARNING_PATTERNS,
  isHighRiskPath,
  isSourceOrResourceFile,
  evaluatePullRequestRisk,
  hasValidOwnerApproval,
  buildCommentMarker,
  hasNeedsHumanCommentForSha,
  formatNeedsHumanComment,
};
