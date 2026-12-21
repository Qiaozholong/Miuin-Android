import { runHistoryTests } from './test_history.mjs';
import { runRenderTests } from './test_render.mjs';

const historyPassed = await runHistoryTests();
const renderPassed = await runRenderTests();

console.log(
  `\nALL PASSED: ${historyPassed.length} history + ${renderPassed.length} render = ${
    historyPassed.length + renderPassed.length
  } test groups.`
);
