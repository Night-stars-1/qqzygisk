import { exec, moduleInfo } from "kernelsu";

type ModuleInfo = { dir: string; version?: string };
let info: ModuleInfo | undefined;

export function getModuleInfo(): ModuleInfo {
  return info ??= JSON.parse(moduleInfo());
}

function markerPath(packageName: string) {
  return `/data/${getModuleInfo().dir}/packages/${packageName}`;
}

async function getState(packageName: string) {
  const { errno, stderr } = await exec(`test -e ${markerPath(packageName)}`);
  if (errno === 0) return true;
  if (errno === 1 && !stderr.trim()) return false;
  throw new Error(stderr.trim() || `退出码 ${errno}`);
}

async function setState(packageName: string, enabled: boolean) {
  const marker = markerPath(packageName);
  return await exec(enabled ? `touch ${marker}` : `rm -f ${marker}`);
}

export { getState, setState };
