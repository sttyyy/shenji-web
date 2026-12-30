import React from 'react';
import {ImagePlus, ScanText, AudioLines, Volume2, Sparkles, X} from 'lucide-react';
export const modes={
 image:['图片生成',ImagePlus,'描述想生成的画面，例如，清晨湖边的木屋，水彩风格'],
 ocr:['图片识别',ScanText,'可选，输入想核对的内容，例如，提取发票号码和税额'],
 asr:['语音转写',AudioLines,'可选，输入想了解的问题，例如，谁负责下周的复核工作？'],
 tts:['文字朗读',Volume2,'输入要朗读的文字']
};

export default function Creation({mode,change,disabled}){
 return <div id="creation-choices" className="creation-bar" role="group" aria-label="AI 创作方式">
   <strong><Sparkles size={17} aria-hidden="true"/>AI 创作</strong>
   {Object.entries(modes).map(([id,[title,Icon]])=><button key={id} type="button" className={'button small '+(id===mode?'primary':'plain')} disabled={disabled} aria-pressed={mode===id} onClick={()=>change(id===mode?'':id)}><Icon size={16}/>{title}</button>)}
   {mode&&<button type="button" disabled={disabled} className="button plain small" aria-label="返回普通对话" onClick={()=>change('')}><X size={16}/>返回对话</button>}
 </div>
}
