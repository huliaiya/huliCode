import { createApp } from 'vue';
import App from './project-snapshot.vue';

const app = createApp(App);
if (window.HuliCodeUI) app.use(window.HuliCodeUI);
app.mount('#app');
