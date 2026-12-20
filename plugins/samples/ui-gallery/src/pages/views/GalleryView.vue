<template>
  <div class="gallery-view">
    <hulicode-group title="列表行">
      <hulicode-row title="默认行" subtitle="标题 + 副标题 + 右箭头" @click="toast('点击了默认行')"></hulicode-row>
      <hulicode-divider></hulicode-divider>
      <hulicode-row title="带徽章" subtitle="插件标签与启用状态" badge="插件" badge-kind="plugin"
        @click="toast('点击了带徽章行')"></hulicode-row>
      <hulicode-divider></hulicode-divider>
      <hulicode-row title="文件图标" subtitle='icon="file"' icon="file" @click="toast('点击了文件行')"></hulicode-row>
      <hulicode-divider></hulicode-divider>
      <hulicode-swipe-row @delete="toast('左滑删除：示例行')">
        <hulicode-row title="左滑删除" subtitle="向左滑动露出删除按钮"></hulicode-row>
      </hulicode-swipe-row>
    </hulicode-group>

    <hulicode-group title="徽章">
      <div class="demo-inline">
        <hulicode-badge text="默认"></hulicode-badge>
        <hulicode-badge text="插件" kind="plugin"></hulicode-badge>
        <hulicode-badge text="已启用" kind="enabled"></hulicode-badge>
      </div>
    </hulicode-group>

    <hulicode-group title="开关">
      <div class="demo-row">
        <span class="demo-label">启用示例</span>
        <hulicode-switch v-model="switchOn"></hulicode-switch>
      </div>
      <hulicode-divider></hulicode-divider>
      <div class="demo-row">
        <span class="demo-label">禁用示例</span>
        <hulicode-switch :model-value="true" :disabled="true"></hulicode-switch>
      </div>
    </hulicode-group>

    <hulicode-group title="输入">
      <hulicode-field label="名称">
        <hulicode-input v-model="name" placeholder="输入名称"></hulicode-input>
      </hulicode-field>
      <hulicode-field label="描述">
        <hulicode-input v-model="description" placeholder="输入描述"></hulicode-input>
      </hulicode-field>
      <hulicode-divider></hulicode-divider>
      <div class="demo-row">
        <span class="demo-label">分段按钮</span>
        <hulicode-segmented v-model="scope" :options="scopeOptions"></hulicode-segmented>
      </div>
    </hulicode-group>

    <hulicode-group title="正文">
      <div class="hulicode-outlined-field hulicode-outlined-field-body">
        <hulicode-textarea v-model="content" placeholder="输入正文"></hulicode-textarea>
      </div>
    </hulicode-group>

    <hulicode-group title="按钮">
      <div class="demo-inline">
        <hulicode-button variant="primary" @click="dialogOpen = true">主要按钮</hulicode-button>
        <hulicode-button @click="toast('普通按钮')">普通按钮</hulicode-button>
        <hulicode-button variant="danger" @click="toast('危险按钮')">危险按钮</hulicode-button>
      </div>
    </hulicode-group>

    <hulicode-group title="空态">
      <hulicode-empty text="这里没有内容"></hulicode-empty>
    </hulicode-group>

    <hulicode-group title="Markdown">
      <hulicode-markdown :text="markdown"></hulicode-markdown>
    </hulicode-group>

    <hulicode-group title="底部弹窗与对话框">
      <hulicode-row title="打开底部弹窗" subtitle="HuliCodeBottomSheet · 下拉或点击小白条关闭" @click="openSheet"></hulicode-row>
      <hulicode-divider></hulicode-divider>
      <hulicode-row title="打开输入弹窗" subtitle="名称输入与保存" @click="dialogName = name; inputDialogOpen = true"></hulicode-row>
      <hulicode-divider></hulicode-divider>
      <hulicode-row title="打开文字确认弹窗" subtitle="说明文字与确认操作" @click="dialogOpen = true"></hulicode-row>
    </hulicode-group>

    <p class="demo-hint">页面里所有组件都来自宿主注入的 HuliCodeUI，插件不需要打包 Vue 或组件代码。</p>
  </div>

  <hulicode-dialog v-model="inputDialogOpen" title="修改名称"
    confirm-text="保存" cancel-text="取消" :confirm-disabled="!dialogName.trim()"
    @confirm="name = dialogName; toast('已保存')">
    <hulicode-field label="名称">
      <hulicode-input v-model="dialogName" placeholder="输入名称"></hulicode-input>
    </hulicode-field>
  </hulicode-dialog>

  <hulicode-dialog v-model="dialogOpen" title="确认操作"
    message="这是宿主提供的确认对话框，样式与 App 的 AlertDialog 一致。"
    confirm-text="确定" cancel-text="取消" @confirm="toast('已确认')"></hulicode-dialog>
</template>

<script lang="ts">
import { defineComponent } from 'vue';

interface GalleryViewData {
  switchOn: boolean;
  name: string;
  description: string;
  content: string;
  scope: string;
  inputDialogOpen: boolean;
  dialogName: string;
  dialogOpen: boolean;
  markdown: string;
}

export default defineComponent({
  emits: ['open-sheet'],
  data(): GalleryViewData {
    return {
      switchOn: true,
      name: '',
      description: '',
      content: '',
      scope: 'project',
      inputDialogOpen: false,
      dialogName: '',
      dialogOpen: false,
      markdown: '# 标题\n\n- 列表项\n- **粗体**\n\n```\ncode\n```'
    };
  },
  computed: {
    scopeOptions: function () {
      return [
        { value: 'project', label: '当前项目' },
        { value: 'global', label: '全局' }
      ];
    }
  },
  methods: {
    openSheet: function () {
      this.$emit('open-sheet');
    },
    toast: function (message: string) {
      if (window.hulicode && hulicode.toast) hulicode.toast(message);
    }
  }
});
</script>

<style>
.gallery-view {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
    .demo-inline {
      display: flex;
      align-items: center;
      gap: 8px;
      flex-wrap: wrap;
      padding: 12px 16px;
    }
</style>
