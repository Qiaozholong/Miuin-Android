import { runCoreTests } from './core.test.mjs';
import { runAgentTests } from './agent.test.mjs';
import { runLinuxTests } from './linux.test.mjs';

const corePassed = await runCoreTests();
const agentPassed = await runAgentTests();
const linuxPassed = await runLinuxTests();

for (const name of [...corePassed, ...agentPassed, ...linuxPassed]) {
  console.log(`PASS ${name}`);
}

const total = corePassed.length + agentPassed.length + linuxPassed.length;
console.log(
  `\nALL PASSED: ${corePassed.length} core + ${agentPassed.length} agent + ${linuxPassed.length} linux = ${total} test groups.`
);
