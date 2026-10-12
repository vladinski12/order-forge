export default {
  extends: ['@commitlint/config-conventional'],
  rules: {
    'type-enum': [2, 'always', ['feat', 'fix', 'test', 'refactor', 'docs', 'chore', 'ci', 'build', 'perf']],
    'scope-enum': [1, 'always', ['ledger', 'gateway', 'orders', 'deploy', 'ci', 'docs', 'deps']],
    'header-max-length': [2, 'always', 72],
  },
};
