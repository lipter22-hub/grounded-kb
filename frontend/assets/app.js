// 占位页逻辑：验证后端 /health 可达（Day 8 会替换为完整的三页面应用）
(function () {
  const badge = document.getElementById('health');

  fetch('/health', { headers: { Accept: 'application/json' } })
    .then((resp) => {
      if (!resp.ok) {
        throw new Error('HTTP ' + resp.status);
      }
      return resp.json();
    })
    .then((data) => {
      badge.textContent = '后端已连接 · ' + (data.status || 'UP');
      badge.classList.remove('pending', 'error');
      badge.classList.add('ok');
    })
    .catch((err) => {
      badge.textContent = '后端未连接：' + err.message;
      badge.classList.remove('pending', 'ok');
      badge.classList.add('error');
    });
})();
