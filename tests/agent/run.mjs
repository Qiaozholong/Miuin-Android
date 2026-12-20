import { runCoreTests } from './core.test.mjs';
import { runAgentTests } from './agent.test.mjs';

const corePassed = await runCoreTests();
const agentPassed = await runAgentTests();

for (const name of [...corePassed, ...agentPassed]) {
  console.log(`PASS ${name}`);
}

console.log(
  `\nALL PASSED: ${corePassed.length} core + ${agentPassed.length} agent = ${corePassed.length + agentPassed.length} test groups.`
);
