// Git 规范 §1 + git-dev-kb [kb:commits/message-format]：type(scope): 中文 subject ≤72 字符，祈使句无句号
// scope 允许既有分层 scope，也允许按业务域与能力命名（如 closure/audit/merchant/workflow），
// 不再把「一个提交只做一件事」的粒度约束错误地表达为 scope 白名单限制。
module.exports = {
  extends: ['@commitlint/config-conventional'],
  rules: {
    'type-enum': [2, 'always', ['feat','fix','docs','style','refactor','perf','test','build','ci','chore','revert']],
    'scope-empty': [2, 'never'],
    'scope-case': [2, 'always', 'kebab-case'],
    'scope-max-length': [2, 'always', 40],
    'subject-max-length': [2, 'always', 72],
    'subject-full-stop': [2, 'never', '.'],
    'header-max-length': [2, 'always', 100],
  },
};
