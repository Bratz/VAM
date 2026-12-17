import type { Meta, StoryObj } from '@storybook/react-vite';
import { AiMark } from './AiMark';

const meta: Meta<typeof AiMark> = {
  title: 'Components/AiMark',
  component: AiMark,
  tags: ['autodocs'],
};
export default meta;
type Story = StoryObj<typeof AiMark>;

export const Playground: Story = {};

export const Sizes: Story = {
  render: () => (
    <div className="flex flex-col gap-4">
      {(['sm', 'md'] as const).map((size) => (
        <div key={size} className="flex items-center gap-3">
          <AiMark size={size} />
          <AiMark size={size} iconOnly />
        </div>
      ))}
      <h3 className="body-strong flex items-center gap-2">Payment route <AiMark /></h3>
    </div>
  ),
};
