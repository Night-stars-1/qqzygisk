<script setup lang="ts">
import { computed, onBeforeMount, reactive, ref } from "vue";
import { exit } from "kernelsu";
import { getModuleInfo, getState, setState } from "./utils/state";

const bridge = (window as Window & { ksu?: { exit?: unknown } }).ksu;
const inManager = !!bridge;
const canExit = typeof bridge?.exit === "function";
const version = ref("");

const apps = [
  { label: "QQ", packageName: "com.tencent.mobileqq", initials: "QQ", color: "#1079c2" },
  { label: "微信", packageName: "com.tencent.mm", initials: "微", color: "#078854" },
  { label: "抖音", packageName: "com.ss.android.ugc.aweme", initials: "抖", color: "#24232d" },
];

const hosts = reactive(apps.map(app => ({
  ...app,
  showIcon: inManager,
  enabled: false,
  known: false,
  loading: false,
  error: "",
})));

type Host = (typeof hosts)[number];
const busy = computed(() => hosts.some(host => host.loading));
const ready = computed(() => hosts.every(host => host.known));
const enabledCount = computed(() => hosts.filter(host => host.enabled).length);

const refresh = async (host: Host) => {
  host.loading = true;
  host.error = "";
  host.showIcon = true;
  try {
    host.enabled = await getState(host.packageName);
    host.known = true;
  } catch (error) {
    host.known = false;
    host.error = `读取状态失败：${error instanceof Error ? error.message : String(error)}`;
  } finally {
    host.loading = false;
  }
};

const update = async (host: Host, enabled: boolean) => {
  host.loading = true;
  host.error = "";
  try {
    const result = await setState(host.packageName, enabled);
    if (result.errno === 0) {
      host.enabled = enabled;
      host.known = true;
    } else {
      const output = [result.stderr, result.stdout]
        .filter(Boolean)
        .join("\n")
        .trim();
      host.error = output || `切换失败（退出码 ${result.errno}）`;
    }
  } catch (error) {
    host.error = `修改失败：${error instanceof Error ? error.message : String(error)}`;
  } finally {
    host.loading = false;
  }
};

const refreshAll = async () => {
  if (!inManager || busy.value) return;
  await Promise.all(hosts.map(refresh));
  if (hosts.some(host => host.known)) version.value = getModuleInfo().version ?? "";
};

onBeforeMount(refreshAll);
</script>

<template>
  <main>
    <div v-if="inManager" class="toolbar">
      <button v-if="canExit" class="back" aria-label="返回 KernelSU" @click="exit()">
        <svg viewBox="0 0 24 24" aria-hidden="true">
          <path d="M20 12H4m8-8-8 8 8 8" />
        </svg>
      </button>
      <button class="refresh" aria-label="刷新应用状态" :disabled="busy" @click="refreshAll">
        <svg viewBox="0 0 24 24" aria-hidden="true">
          <path d="M20 10a8 8 0 1 0-.9 6M20 4v6h-6" />
        </svg>
        刷新
      </button>
    </div>

    <header>
      <div>
        <h1>qqhook</h1>
        <span v-if="version" class="version">v{{ version }}</span>
      </div>
      <svg class="art" viewBox="0 0 136 108" aria-hidden="true">
        <g fill="var(--primaryContainer)">
          <rect x="24" y="12" width="84" height="84" rx="21" />
          <rect x="24" y="12" width="84" height="84" rx="21" transform="rotate(30 66 54)" />
          <rect x="24" y="12" width="84" height="84" rx="21" transform="rotate(60 66 54)" />
        </g>
        <g transform="rotate(-10 66 54)">
          <path fill="var(--primary)" d="M67 26c-20 0-33 11-33 26 0 8 4 15 12 20l-4 11q-1 4 3 2l16-7 6 1c19 0 32-11 32-27S86 26 67 26Z" />
          <path stroke="var(--onPrimary)" stroke-width="4" stroke-linecap="round" fill="none"
                d="M55 45v5m22-5v5M57 59q9 9 18 0" />
        </g>
        <path fill="var(--tertiary)" d="M111 2q2 17 18 19-16 2-18 19-2-17-18-19 16-2 18-19M17 70q1 11 12 12-11 1-12 12-1-11-12-12 11-1 12-12" />
      </svg>
    </header>

    <section aria-labelledby="apps-title">
      <div class="summary">
        <h2 id="apps-title">应用开关</h2>
        <span v-if="ready" aria-live="polite">已启用 {{ enabledCount }} / {{ hosts.length }}</span>
      </div>
      <ul>
        <li v-for="host in hosts" :key="host.packageName">
          <button
            class="row"
            role="switch"
            :aria-label="host.label"
            :aria-checked="host.known && host.enabled"
            :aria-busy="host.loading"
            :disabled="host.loading || !host.known"
            @click="update(host, !host.enabled)"
          >
            <img
              v-if="host.showIcon"
              class="icon"
              :src="`ksu://icon/${host.packageName}`"
              alt=""
              @error="host.showIcon = false"
            />
            <span v-else class="icon fallback" aria-hidden="true" :style="{ background: host.color }">
              {{ host.initials }}
            </span>
            <span class="app">
              <span class="name">{{ host.label }}</span>
              <span class="package">{{ host.packageName }}</span>
            </span>
            <span class="switch" :class="{ unknown: !host.known }" aria-hidden="true">
              <span class="thumb">
                <span v-if="host.loading" class="spinner"></span>
                <svg v-else-if="host.enabled && host.known" viewBox="0 0 24 24">
                  <path d="m5 12 4.5 4.5L19 7" />
                </svg>
              </span>
            </span>
          </button>
          <p v-if="host.error" class="error" role="alert">{{ host.error }}</p>
        </li>
      </ul>
    </section>

    <p class="hint">
      <svg viewBox="0 0 24 24" aria-hidden="true">
        <circle cx="12" cy="12" r="9" /><path d="M12 11v5m0-9v.5" />
      </svg>
      {{ inManager ? "修改后，重启对应应用即可生效。" : "请在 KernelSU 管理器中打开此页以修改设置。" }}
    </p>
  </main>
</template>
