import { runCoreTests } from './core.test.mjs';
import { runAgentTests } from './agent.test.mjs';
import { runLinuxTests } from './linux.test.mjs';
import { runModelTests } from './model.test.mjs';

const corePassed = await runCoreTests();
const agentPassed = await runAgentTests();
const linuxPassed = await runLinuxTests();
const modelPassed = await runModelTests();

for (const name of [...corePassed, ...agentPassed, ...linuxPassed, ...modelPassed]) {
  console.log(`PASS ${name}`);
}

const total = corePassed.length + agentPassed.length + linuxPassed.length + modelPassed.length;
console.log(
  `\nALL PASSED: ${corePassed.length} core + ${agentPassed.length} agent + ${linuxPassed.length} linux + ${modelPassed.length} model = ${total} test groups.`
);
